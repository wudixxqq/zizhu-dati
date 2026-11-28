package com.local.quizassist

import com.local.quizassist.core.model.BankOption
import com.local.quizassist.core.model.Question
import com.local.quizassist.core.model.QuestionType
import com.local.quizassist.core.matcher.QuestionMatcher
import com.local.quizassist.core.answer.ScreenOptionMatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MatcherTest {

    // 用题库真实样例构造
    private val bank = listOf(
        Question(
            QuestionType.SINGLE,
            "在心肺复苏急救中推荐的每次吹气时间为[  ]。",
            listOf(BankOption('A', "小于1秒"), BankOption('B', "1-2秒"), BankOption('C', "超过2秒")),
            "B", listOf("1-2秒")
        ),
        Question(
            QuestionType.SINGLE,
            "按最新国际心肺复苏指南要求，胸外心脏按压频率为[  ]。",
            listOf(BankOption('A', "80-100次/分"), BankOption('B', "约100次/分"), BankOption('C', "100—120次/分")),
            "C", listOf("100—120次/分")
        ),
        Question(
            QuestionType.MULTIPLE,
            "在处理烧伤患者时，以下哪些措施恰当的有(   )",
            listOf(
                BankOption('A', "立即涂抹药膏"), BankOption('B', "消除烧伤原因"),
                BankOption('C', "用酒精消毒"), BankOption('D', "用无菌纱布包扎伤口")
            ),
            "BD", listOf("消除烧伤原因", "用无菌纱布包扎伤口")
        )
    )

    private val matcher = QuestionMatcher(bank)

    @Test
    fun `截图题干精确命中`() {
        val r = matcher.match("1.在心肺复苏急救中推荐的每次吹气时间为[  ]。（）")
        assertTrue(r != null && r.byExact)
        assertEquals(listOf("1-2秒"), r!!.question.answerTexts)
    }

    @Test
    fun `OCR错字相似度兜底`() {
        // 「的」被 OCR 成「旳」+ 漏掉占位符
        val r = matcher.match("在心肺复苏急救中推荐旳每次吹气时间为")
        assertTrue("相似度应达到阈值: ${r?.score}", r != null && !r.byExact)
        assertEquals("在心肺复苏急救中推荐的每次吹气时间为[  ]。", r!!.question.stem)
    }

    @Test
    fun `不相关题干返回null`() {
        assertNull(matcher.match("完全无关的一条文本内容哦"))
    }

    @Test
    fun `多选题屏幕乱序命中`() {
        // 屏幕 OCR 选项乱序（B 题库选项出现在屏幕第 1 位、D 在屏幕第 0 位）
        val r = ScreenOptionMatcher.match(
            QuestionType.MULTIPLE,
            listOf("消除烧伤原因", "用无菌纱布包扎伤口"),
            listOf("用无菌纱布包扎伤口", "立即涂抹药膏", "消除烧伤原因", "用酒精消毒")
        )
        assertTrue(r.isComplete)
        assertEquals(listOf(0, 2), r.optionIndices)
    }

    @Test
    fun `判断题同义匹配`() {
        val r = ScreenOptionMatcher.match(
            QuestionType.JUDGE, listOf("对"),
            listOf("正确", "错误")
        )
        assertTrue(r.isComplete)
        assertEquals(listOf(0), r.optionIndices)
    }

    @Test
    fun `屏幕缺失答案选项时报告unmatched`() {
        val r = ScreenOptionMatcher.match(
            QuestionType.SINGLE, listOf("超过2秒"),
            listOf("小于1秒", "1-2秒")
        )
        assertFalse(r.isComplete)
        assertEquals(listOf("超过2秒"), r.unmatchedAnswers)
    }

    @Test
    fun `两个答案命中同一屏幕选项报conflict`() {
        val r = ScreenOptionMatcher.match(
            QuestionType.MULTIPLE,
            listOf("消除烧伤原因", "消除烧伤原因"), // 题库重复数据场景
            listOf("消除烧伤原因", "其他选项")
        )
        assertTrue(r.conflict)
        assertFalse(r.isComplete)
    }
}
