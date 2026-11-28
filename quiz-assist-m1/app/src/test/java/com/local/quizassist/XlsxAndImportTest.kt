package com.local.quizassist

import com.local.quizassist.data.db.QuestionDao
import com.local.quizassist.data.db.QuestionEntity
import com.local.quizassist.data.import.QuestionBankImporter
import com.local.quizassist.data.xlsx.MiniXlsxReader
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class XlsxAndImportTest {

    private fun tempBank(): File =
        File.createTempFile("bank", ".xlsx").apply {
            writeBytes(TestXlsx.bank())
            deleteOnExit()
        }

    @Test
    fun `xlsx解析_共享字符串与内联字符串`() {
        val sheets = MiniXlsxReader().read(tempBank())
        assertEquals(2, sheets.size)
        assertEquals("单选题", sheets[0].name)
        assertEquals("判断题", sheets[1].name)

        val s1 = sheets[0].rows
        assertEquals(3, s1.size)               // 表头 + 数据 + 重复行
        assertEquals("题干", s1[0][0])
        assertEquals("A、小于1秒#B、1-2秒#C、超过2秒", s1[1][1])
        assertEquals("B", s1[1][2])

        // 判断题第 2 行 A 列为 inlineStr
        assertEquals("骨折伤员固定伤处力求稳妥牢固。", sheets[1].rows[1][0])
        assertEquals("对#错", sheets[1].rows[1][1])
    }

    @Test
    fun `导入落库并跨sheet去重`() = runBlocking {
        val dao = FakeDao()
        val report = QuestionBankImporter(dao).import(tempBank())

        // 单选题 sheet：2 行数据，第 2 行与第 1 行题干重复 → 入库 1 题
        assertEquals(1, report.perSheet["单选题"])
        assertEquals(1, report.perSheet["判断题"])
        assertEquals(1, report.duplicates)
        assertEquals(2, report.imported)
        assertEquals(2, dao.count())

        val all = dao.getAll()
        assertTrue(all.all { it.normalizedStem.isNotEmpty() })
        val single = all.first { it.sourceSheet == "单选题" }.toQuestion()
        assertEquals(listOf("1-2秒"), single.answerTexts)
    }

    @Test
    fun `重复导入为全量替换`() = runBlocking {
        val dao = FakeDao()
        val importer = QuestionBankImporter(dao)
        importer.import(tempBank())
        importer.import(tempBank())
        assertEquals(2, dao.count()) // 不是 4
    }

    private class FakeDao : QuestionDao {
        val rows = mutableListOf<QuestionEntity>()
        override suspend fun insertAll(questions: List<QuestionEntity>) { rows += questions }
        override suspend fun clear() = rows.clear()
        override suspend fun getAll(): List<QuestionEntity> = rows.toList()
        override suspend fun count(): Int = rows.size
    }
}
