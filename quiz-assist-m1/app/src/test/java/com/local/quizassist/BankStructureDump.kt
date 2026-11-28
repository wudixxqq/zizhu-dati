package com.local.quizassist

import com.local.quizassist.core.TextNormalizer
import com.local.quizassist.data.import.QuestionBankParser
import com.local.quizassist.data.xlsx.MiniXlsxReader
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 一次性诊断：把题库的真实结构、解析/去重损耗、以及小程序题目是否收录全部打印出来。
 */
class BankStructureDump {

    @Test
    fun dump() {
        val file = System.getProperty("quiz.bank")?.let { File(it) }?.takeIf { it.exists() }
        assumeTrue("题库不存在", file != null)
        val sheets = MiniXlsxReader().read(file!!)
        println("=== sheets=${sheets.size} ===")

        val all = mutableListOf<com.local.quizassist.core.model.Question>()
        for (sheet in sheets) {
            println("\n--- sheet=${sheet.name} rows=${sheet.rows.size} ---")
            sheet.rows.take(3).forEachIndexed { i, r ->
                println("  row$i = ${r.map { c -> c?.take(60) }.toList()}")
            }
            val parsed = QuestionBankParser.parse(sheet.name, sheet.rows)
            println("  parsed=${parsed.questions.size} skipped=${parsed.skipped.size}")
            parsed.skipped.take(6).forEach { println("   skip row${it.row}: ${it.reason}") }
            all += parsed.questions
        }

        val seen = HashSet<String>()
        val kept = all.filter { seen.add(TextNormalizer.normalize(it.stem)) }
        println("\n=== parsed=${all.size} 去重后=${kept.size} 丢失=${all.size - kept.size} ===")

        // 今日真机出现过的题干（OCR 实际读到的）
        val platformStems = listOf(
            "判断意识、呼吸、脉搏,以确定患者心跳呼吸",
            "在心肺复苏过程中,应尽量减少中断胸外按压",
            "颅脑损伤后,患者的鼻腔和耳腔有液体流出",
            "使用各类特种设备（不含气瓶）总量",
            "《化工和危险化学品生产经营企业重大生产安全事故隐患判定",
            "《劳动法》作为我国第一部全面调整劳",
            "心脏骤停发生后,在()内,患者即会意识",
            "成人胸外心脏按压的正确位置是",
            "危险化学品有()种主标志",
            "创伤发生后,对颈部损伤患者,可使用",
            "生产、使用单位应当建立健全特种设备安全"
        )
        println("\n=== 小程序题目在题库中的存在性 ===")
        for (ps in platformStems) {
            val n = TextNormalizer.normalize(ps)
            val hits = kept.filter { TextNormalizer.normalize(it.stem).contains(n) }
            val partial = kept.filter {
                val s = TextNormalizer.normalize(it.stem)
                s.length >= 6 && (s.contains(n.take(6)) || n.contains(s.take(6)))
            }
            val label = when {
                hits.isNotEmpty() -> "✅ 完全包含(${hits.size})"
                partial.isNotEmpty() -> "⚠️ 首行相似(${partial.size})"
                else -> "❌ 未收录"
            }
            println("  $label  ${ps.take(22)}")
            if (hits.isEmpty() && partial.isNotEmpty()) {
                println("      相似例：${partial.take(2).joinToString(" | ") { it.stem.take(30) + " →" + it.answerTexts }}")
            }
        }

        // 题库与小程序题量的量级对比
        println("\n=== 题库题型分布 ===")
        kept.groupBy { it.type }.forEach { (t, list) -> println("  $t: ${list.size}") }
    }
}
