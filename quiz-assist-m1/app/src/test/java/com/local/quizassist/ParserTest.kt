package com.local.quizassist

import com.local.quizassist.core.model.QuestionType
import com.local.quizassist.data.import.QuestionBankParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ParserTest {

    private val header = listOf("题干", "选项", "答案", "难度", "题型", "试题解析")

    @Test
    fun `单选题答案字母转文字`() {
        val rows = listOf(
            header,
            listOf(
                "按最新国际心肺复苏指南要求，胸外心脏按压频率为[  ]。",
                "A、80-100次/分#B、约100次/分#C、100—120次/分",
                "C", "中", "单选题", ""
            )
        )
        val parsed = QuestionBankParser.parse("单选题", rows)
        assertEquals(1, parsed.questions.size)
        val q = parsed.questions[0]
        assertEquals(QuestionType.SINGLE, q.type)
        assertEquals(listOf("100—120次/分"), q.answerTexts)
        assertEquals(3, q.options.size)
        assertEquals('C', q.options[2].letter)
    }

    @Test
    fun `多选题字母组合转文字`() {
        val rows = listOf(
            header,
            listOf(
                "在处理烧伤患者时，以下哪些措施恰当的有(   )",
                "A、立即涂抹药膏#B、消除烧伤原因#C、用酒精消毒#D、用无菌纱布包扎伤口",
                "BD", "中", "多选题", ""
            )
        )
        val q = QuestionBankParser.parse("多选题", rows).questions.single()
        assertEquals(QuestionType.MULTIPLE, q.type)
        assertEquals(listOf("消除烧伤原因", "用无菌纱布包扎伤口"), q.answerTexts)
    }

    @Test
    fun `判断题文字答案`() {
        val rows = listOf(
            header,
            listOf(
                "骨折伤员固定伤处力求稳妥牢固，要固定骨折的两端和上下两个关节。",
                "对#错", "对", "中", "判断题", ""
            )
        )
        val q = QuestionBankParser.parse("判断题", rows).questions.single()
        assertEquals(QuestionType.JUDGE, q.type)
        assertEquals(listOf("对"), q.answerTexts)
        assertNull(q.options[0].letter)
    }

    @Test
    fun `答案字母不在选项中时跳过并记录原因`() {
        val rows = listOf(
            header,
            listOf("某题干", "A、甲#B、乙#C、丙", "F", "易", "单选题", "")
        )
        val parsed = QuestionBankParser.parse("单选题", rows)
        assertTrue(parsed.questions.isEmpty())
        assertTrue(parsed.skipped.single().reason.contains("F"))
    }

    @Test
    fun `按表头动态定位列序`() {
        // 打乱列序：选项在题干前
        val rows = listOf(
            listOf("选项", "答案", "题干", "题型"),
            listOf("A、甲#B、乙", "B", "某题干", "单选题")
        )
        val q = QuestionBankParser.parse("单选题", rows).questions.single()
        assertEquals(listOf("乙"), q.answerTexts)
    }

    private fun assertNull(x: Char?) = org.junit.Assert.assertNull(x)
}
