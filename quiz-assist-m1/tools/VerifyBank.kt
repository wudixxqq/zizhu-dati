package com.local.quizassist

import com.local.quizassist.core.TextNormalizer
import com.local.quizassist.core.matcher.QuestionMatcher
import com.local.quizassist.data.import.QuestionBankParser
import com.local.quizassist.data.xlsx.MiniXlsxReader
import java.io.File

/**
 * 真实题库校验入口：
 *   java -cp ... com.local.quizassist.VerifyBankKt <题库.xlsx>
 * 校验：解析数、去重数、跳过原因、全部题干自匹配、答案文字映射非空。
 */
fun main(args: Array<String>) {
    val file = File(args[0])
    val sheets = MiniXlsxReader().read(file)
    println("sheets=${sheets.size}")

    val seen = HashSet<String>()
    val kept = mutableListOf<Pair<String, com.local.quizassist.core.model.Question>>() // sheet to question
    var duplicates = 0

    for (sheet in sheets) {
        val parsed = QuestionBankParser.parse(sheet.name, sheet.rows)
        var sheetKept = 0
        for (q in parsed.questions) {
            val key = TextNormalizer.normalize(q.stem)
            if (key.isNotEmpty() && seen.add(key)) {
                kept += sheet.name to q
                sheetKept++
            } else duplicates++
        }
        println("sheet=${sheet.name} rows=${sheet.rows.size} parsed=${parsed.questions.size} kept=$sheetKept skipped=${parsed.skipped.size}")
        parsed.skipped.take(5).forEach { println("  skip row${it.row}: ${it.reason}") }
    }

    println("imported=${kept.size} duplicates=$duplicates")

    // 校验 1：每题答案文字非空（导入器已保证，这里复核）
    val emptyAnswers = kept.count { it.second.answerTexts.isEmpty() }
    println("emptyAnswerTexts=$emptyAnswers")

    // 校验 2：全部题干在 Matcher 中自匹配成功（精确命中）
    val questions = kept.map { it.second }
    val matcher = QuestionMatcher(questions)
    var exact = 0
    var fuzzy = 0
    var miss = 0
    for (q in questions) {
        val r = matcher.match(q.stem)
        when {
            r == null -> { miss++; println("  MISS: ${q.stem.take(30)}") }
            r.byExact -> exact++
            else -> { fuzzy++; println("  FUZZY(${r.score}): ${q.stem.take(30)}") }
        }
    }
    println("selfMatch: exact=$exact fuzzy=$fuzzy miss=$miss")

    // 校验 3：多选题答案文字数 = 答案字母数
    val badMulti = kept.count { (sheet, q) ->
        sheet != "判断题" && q.type == com.local.quizassist.core.model.QuestionType.MULTIPLE &&
            q.answerTexts.size != q.answer.count { it in 'A'..'Z' }
    }
    println("badMultipleAnswerCount=$badMulti")
}
