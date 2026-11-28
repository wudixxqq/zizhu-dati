package com.local.quizassist.data.import

import com.local.quizassist.core.TextNormalizer
import com.local.quizassist.data.db.QuestionDao
import com.local.quizassist.data.db.QuestionEntity
import com.local.quizassist.data.xlsx.MiniXlsxReader
import java.io.File

/**
 * 导入编排：解析 → 跨来源去重 → 落库（全量替换）。
 * 题干归一化后作为去重键（题库实测存在约 18 题重复）。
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
        val skipped: List<String>
    )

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
        val seen = HashSet<String>()
        var duplicates = 0

        for (sheet in sheets) {
            val parsed = QuestionBankParser.parse(sheet.name, sheet.rows)
            skipped += parsed.skipped.map { "第${it.row}行：${it.reason}" }
            var count = 0
            for (q in parsed.questions) {
                val key = TextNormalizer.normalize(q.stem)
                if (key.isNotEmpty() && !seen.add(key)) {
                    duplicates++
                    continue
                }
                entities += QuestionEntity.fromQuestion(q, sheet.name)
                count++
            }
            perSheet[sheet.name] = count
        }
        return persist(entities, perSheet, skipped, duplicates)
    }

    private suspend fun importText(file: File): Report {
        val text = file.readText(Charsets.UTF_8)
        val parsed = BankTextParser.parse(text)
        val entities = mutableListOf<QuestionEntity>()
        val seen = HashSet<String>()
        var duplicates = 0
        for (q in parsed.questions) {
            val key = TextNormalizer.normalize(q.stem)
            if (key.isNotEmpty() && !seen.add(key)) {
                duplicates++
                continue
            }
            entities += QuestionEntity.fromQuestion(q, "明文题库")
        }
        return persist(
            entities, linkedMapOf("明文题库" to entities.size),
            parsed.skipped.map { "第${it.line}行：${it.reason}" }, duplicates
        )
    }

    private suspend fun persist(
        entities: List<QuestionEntity>,
        perSheet: Map<String, Int>,
        skipped: List<String>,
        duplicates: Int
    ): Report {
        dao.clear()
        if (entities.isNotEmpty()) dao.insertAll(entities)
        return Report(perSheet, entities.size, duplicates, skipped)
    }
}
