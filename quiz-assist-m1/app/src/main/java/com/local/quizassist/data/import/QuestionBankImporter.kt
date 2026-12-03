package com.local.quizassist.data.import

import com.local.quizassist.core.TextNormalizer
import com.local.quizassist.core.model.Question
import com.local.quizassist.data.db.QuestionDao
import com.local.quizassist.data.db.QuestionEntity
import com.local.quizassist.data.xlsx.MiniXlsxReader
import java.io.File

/**
 * 导入编排：解析 → 跨来源去重 → 落库（全量替换）。
 * 题干归一化后作为去重键（题库实测存在约 18 题重复）。
 *
 * 优化项4（题干匹配 v3.0）：归一化同形但**内容不同**的题不再静默丢弃——
 * 全部保留并记告警，运行时由 exactIndex 同形多题 → 消歧三通道按屏幕选项区分；
 * 仅与已收录题**完全同内容**（题型/答案/选项文字一致）的才算真重复。
 *
 * 支持两种源（按文件内容嗅探，不看扩展名）：
 * - xlsx：原《素质提升培训题库.xlsx》多 sheet 版式；
 * - txt：[BankTextParser] 明文格式（题干(答案) + 选项行），可读可手改。
 */
class QuestionBankImporter(private val dao: QuestionDao) {

    data class Report(
        /** 每个来源实际入库的题数 */
        val perSheet: Map<String, Int>,
        val imported: Int,
        val duplicates: Int,
        val skipped: List<String>,
        /** 同形不同内容保留告警（优化项4） */
        val warnings: List<String> = emptyList()
    )

    /** 去重器：同形不同内容保留 + 告警；完全同内容计重复丢弃 */
    private class Deduper {
        val warnings = mutableListOf<String>()
        var duplicates = 0
        private val seen = LinkedHashMap<String, MutableList<Question>>()

        /** @return true=完全重复，丢弃 */
        fun accept(q: Question): Boolean {
            val key = TextNormalizer.normalize(q.stem)
            if (key.isEmpty()) return false
            val bucket = seen[key]
            if (bucket == null) {
                seen[key] = mutableListOf(q)
                return false
            }
            if (bucket.any { sameContent(it, q) }) {
                duplicates++
                return true
            }
            bucket += q
            warnings += "题干同形不同答案：「${q.stem.take(24)}」与已收录题归一化后同形，" +
                "保留双条目（运行时按屏幕选项消歧）"
            return false
        }

        private fun sameContent(a: Question, b: Question): Boolean =
            a.type == b.type && a.answer.trim() == b.answer.trim() &&
                a.options.map { it.text.trim() } == b.options.map { it.text.trim() }
    }

    suspend fun import(file: File): Report {
        return if (isXlsx(file)) importXlsx(file) else importText(file)
    }

    /** xlsx 是 zip 包（PK 头），否则按明文题库处理 */
    private fun isXlsx(file: File): Boolean = runCatching {
        file.inputStream().use { input ->
            val head = ByteArray(4)
            val read = input.read(head)
            read == 4 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte()
        }
    }.getOrDefault(false)

    private suspend fun importXlsx(file: File): Report {
        val sheets = MiniXlsxReader().read(file)
        val entities = mutableListOf<QuestionEntity>()
        val skipped = mutableListOf<String>()
        val perSheet = linkedMapOf<String, Int>()
        val dedup = Deduper()

        for (sheet in sheets) {
            val parsed = QuestionBankParser.parse(sheet.name, sheet.rows)
            skipped += parsed.skipped.map { "第${it.row}行：${it.reason}" }
            var count = 0
            for (q in parsed.questions) {
                if (dedup.accept(q)) continue
                entities += QuestionEntity.fromQuestion(q, sheet.name)
                count++
            }
            perSheet[sheet.name] = count
        }
        return persist(entities, perSheet, skipped, dedup.duplicates, dedup.warnings)
    }

    private suspend fun importText(file: File): Report {
        val text = file.readText(Charsets.UTF_8)
        val parsed = BankTextParser.parse(text)
        val entities = mutableListOf<QuestionEntity>()
        val dedup = Deduper()
        for (q in parsed.questions) {
            if (dedup.accept(q)) continue
            entities += QuestionEntity.fromQuestion(q, "明文题库")
        }
        return persist(
            entities, linkedMapOf("明文题库" to entities.size),
            parsed.skipped.map { "第${it.line}行：${it.reason}" },
            dedup.duplicates, dedup.warnings
        )
    }

    private suspend fun persist(
        entities: List<QuestionEntity>,
        perSheet: Map<String, Int>,
        skipped: List<String>,
        duplicates: Int,
        warnings: List<String> = emptyList()
    ): Report {
        dao.clear()
        if (entities.isNotEmpty()) dao.insertAll(entities)
        return Report(perSheet, entities.size, duplicates, skipped, warnings)
    }
}
