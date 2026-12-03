package com.local.quizassist

import com.local.quizassist.core.TextNormalizer
import com.local.quizassist.core.matcher.QuestionMatcher
import com.local.quizassist.core.model.BankOption
import com.local.quizassist.core.model.Question
import com.local.quizassist.core.model.QuestionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 优化项2（题干匹配 v3.0）：UI 题型标签前缀剥离 + anchorWindow 4→6。
 * 真机 L4：屏幕标签被 OCR 并进题干行首，清洗后残留超出锚定窗口 → 截断通道被击穿。
 */
class UiLabelAnchorTest {

    @Test
    fun `方括号标签与题号一并剥净`() {
        val clean = TextNormalizer.normalize("心肺复苏的按压频率为每分钟多少次")
        assertEquals(clean, TextNormalizer.normalize("★[单选] 12.心肺复苏的按压频率为每分钟多少次"))
        assertEquals(clean, TextNormalizer.normalize("【单选题】12、心肺复苏的按压频率为每分钟多少次"))
        assertEquals(clean, TextNormalizer.normalize("12.单选题：心肺复苏的按压频率为每分钟多少次"))
        assertEquals(clean, TextNormalizer.normalize("（必答题）心肺复苏的按压频率为每分钟多少次"))
    }

    @Test
    fun `裸标签必须后跟分隔符才剥_正常题干不误伤`() {
        // 「判断题的答题时限」「判断火场方向」以标签词开头但属于题干正文 → 不剥
        assertEquals(
            "判断题的答题时限是3分钟",
            TextNormalizer.normalize("判断题的答题时限是3分钟")
        )
        assertEquals(
            "判断火场逃生方向是否正确",
            TextNormalizer.normalize("判断火场逃生方向是否正确")
        )
    }

    @Test
    fun `题干内括号占位符不受影响`() {
        val r = TextNormalizer.normalize("《安全生产法》自（ ）实施")
        assertEquals("安全生产法自实施", r)
    }

    @Test
    fun `首部5字噪声-窗口6命中截断通道而窗口4失败`() {
        val stem = "生产经营单位应当对从业人员进行安全生产教育和培训保证从业人员具备必要的安全生产知识"
        val bank = listOf(
            Question(
                QuestionType.SINGLE, stem,
                listOf(BankOption('A', "对"), BankOption('B', "错")), "A", listOf("对")
            )
        )
        // 5 个题库中不存在的噪声字粘在截断题干前
        val ocr = "甲乙丙丁戊" + stem.take(30)
        val m6 = QuestionMatcher(bank, anchorWindow = 6)
        val r = m6.match(ocr)
        assertTrue("窗口6应经锚定通道命中截断题", r != null && r.truncated)
        val m4 = QuestionMatcher(bank, anchorWindow = 4)
        assertNull("旧窗口4同样输入必然失配（回归对照）", m4.match(ocr))
    }

    @Test
    fun `默认窗口已放宽为6`() {
        val stem = "生产经营单位应当对从业人员进行安全生产教育和培训保证从业人员具备必要的安全生产知识"
        val m = QuestionMatcher(
            listOf(
                Question(
                    QuestionType.SINGLE, stem,
                    listOf(BankOption('A', "对"), BankOption('B', "错")), "A", listOf("对")
                )
            )
        )
        assertTrue(m.match("甲乙丙丁戊" + stem.take(30))?.truncated == true)
    }
}
