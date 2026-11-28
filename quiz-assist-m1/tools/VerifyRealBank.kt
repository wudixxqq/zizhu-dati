package com.local.quizassist

import com.local.quizassist.core.TextNormalizer
import com.local.quizassist.core.matcher.QuestionMatcher
import com.local.quizassist.core.model.QuestionType
import com.local.quizassist.data.import.QuestionBankParser
import com.local.quizassist.data.xlsx.MiniXlsxReader
import java.io.File

/**
 * 真实题库全链路验证 + 真实题干样本导出。
 * 用法: java ... VerifyRealBankKt <xlsx路径> [样本输出文件]
 */
fun main(args: Array<String>) {
    if (args.isEmpty()) {
        println("用法: VerifyRealBankKt <xlsx> [samplesOut]")
        return
    }
    val file = File(args[0])
    if (!file.exists()) {
        println("题库文件不存在: ${file.absolutePath}")
        return
    }
    val reader = MiniXlsxReader()
    val sheets = reader.read(file)
    println("sheet 数: ${sheets.size}")

    var all = mutableListOf<com.local.quizassist.core.model.Question>()
    val seen = mutableSetOf<String>()
    var dup = 0
    var skipped = 0

    for (sheet in sheets) {
        val parsed = QuestionBankParser.parse(sheet.name, sheet.rows)
        skipped += parsed.skipped.size
        var sDup = 0
        for (q in parsed.questions) {
            val key = TextNormalizer.normalize(q.stem)
            if (seen.add(key)) all += q else { dup++; sDup++ }
        }
        val byType = parsed.questions.groupBy { it.type }
            .mapValues { it.value.size }
        println("${sheet.name}: 解析=${parsed.questions.size} 去重后新增=${parsed.questions.size - sDup} 重复=$sDup 跳过=${parsed.skipped.size} 明细=$byType")
        if (parsed.skipped.isNotEmpty()) {
            println("  跳过示例: " + parsed.skipped.take(3).joinToString(" | ") { "${it.row}:${it.reason}" })
        }
    }
    println("---- 汇总 ----")
    println("总导入=${all.size} 重复=$dup 跳过=$skipped")
    println("按类型: " + all.groupBy { it.type }.mapValues { it.value.size })

    // 自匹配验证：题库题干 → 题库 → 应 exact 命中
    val matcher = QuestionMatcher(all)
    var exact = 0
    var nonExact = 0
    var fail = 0
    for (q in all) {
        val r = matcher.match(q.stem)
        when {
            r == null -> { fail++; if (fail <= 5) println("  自匹配失败: ${q.stem.take(30)}") }
            r.byExact -> exact++
            else -> { nonExact++; if (nonExact <= 5) println("  非精确(${r.score}): ${q.stem.take(30)}") }
        }
    }
    println("自匹配: exact=$exact 非exact=$nonExact 失败=$fail")

    // 答案文字映射验证：每个答案字母都能翻译成文字
    var answerErr = 0
    for (q in all) {
        if (q.type == QuestionType.JUDGE) continue
        val letters = q.answer.uppercase().filter { it in 'A'..'Z' }.toList().distinct()
        val mapped = letters.mapNotNull { l -> q.options.firstOrNull { it.letter == l }?.text }
        if (mapped.size != letters.size) {
            answerErr++
            if (answerErr <= 5) println("  答案映射失败: ${q.stem.take(25)} ans=${q.answer} opts=${q.options}")
        }
        if (q.answerTexts.isEmpty()) {
            answerErr++
            println("  答案文字为空: ${q.stem.take(25)} ans=${q.answer}")
        }
    }
    println("答案文字映射错误: $answerErr")

    // 导出真实题干样本（供解析器适配）
    if (args.size > 1) {
        val out = File(args[1])
        out.writeText(all.joinToString("\n") { "【${it.type}】${it.stem}" })
        println("题干样本已导出: ${out.absolutePath} (${all.size} 行)")
    }
}
