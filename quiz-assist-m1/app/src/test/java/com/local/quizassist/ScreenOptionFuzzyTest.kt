package com.local.quizassist

import com.local.quizassist.core.answer.ScreenOptionMatcher
import com.local.quizassist.core.model.QuestionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 选项文字模糊兜底：OCR 会把选项识错字
 * （真机实测「瞳孔散大」→「瞳乳歆大」，LCS=0.5 低于 0.8 阈值 → 找不到答案 → 暂停）。
 * 兜底必须「唯一且明显领先」，否则宁可暂停。
 */
class ScreenOptionFuzzyTest {

    @Test
    fun `选项被识成错字时唯一候选可匹配`() {
        val r = ScreenOptionMatcher.match(
            QuestionType.SINGLE,
            listOf("瞳孔散大"),
            listOf("恢复自主呼吸", "瞳乳歆大", "可触及大动脉搏动")
        )
        assertTrue("应匹配到 OCR 错字的那一项", r.isComplete)
        assertEquals(listOf(1), r.optionIndices)
    }

    @Test
    fun `相似候选接近时宁可不匹配`() {
        // 「10秒」对「10分钟」的相似度 0.5，但与「30秒」的差距不够大 → 不得乱配
        val r = ScreenOptionMatcher.match(
            QuestionType.SINGLE,
            listOf("10秒"),
            listOf("30秒", "10分钟")
        )
        assertFalse("候选接近时必须放弃", r.isComplete)
        assertEquals(listOf("10秒"), r.unmatchedAnswers)
    }

    @Test
    fun `短答案不参与模糊匹配`() {
        val r = ScreenOptionMatcher.match(
            QuestionType.SINGLE,
            listOf("对"),
            listOf("对", "错")
        )
        // 精确匹配本来就该命中，这里确认短答案不会引入误配
        assertTrue(r.isComplete)
        assertEquals(listOf(0), r.optionIndices)
    }

    @Test
    fun `精确匹配优先级不变`() {
        val r = ScreenOptionMatcher.match(
            QuestionType.SINGLE,
            listOf("不超过7秒钟"),
            listOf("不超过7秒钟", "不超过15秒钟")
        )
        assertEquals(listOf(0), r.optionIndices)
    }
}
