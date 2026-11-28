package com.local.quizassist

import com.local.quizassist.core.TextNormalizer
import com.local.quizassist.engine.FlowPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「无选项」停滞探测器回归（真机 q28 死循环修复：题干正常但选项区空白时，
 * 必须在有限轮内告警暂停，而不是「识别中↔匹配中」无限空转）。
 */
class NoQuestionStallTest {

    @Test
    fun `同一题连续累计达到上限触发`() {
        val s = FlowPolicy.NoQuestionStall(limit = 4)
        val stem = "构成级重大危险源危险化学品罐区各储罐进出液相物料管道未实现紧急切断功能或功能失效"
        assertEquals(1, s.record(stem))
        assertEquals(2, s.record(stem))
        assertEquals(3, s.record(stem))
        assertFalse(s.reached())
        assertEquals(4, s.record(stem))
        assertTrue("第 4 轮应触发暂停", s.reached())
    }

    @Test
    fun `换题从1重新计`() {
        val s = FlowPolicy.NoQuestionStall(limit = 3)
        s.record("甲题干")
        s.record("甲题干")
        assertEquals("换题应重置为 1", 1, s.record("乙题干"))
        assertFalse(s.reached())
    }

    @Test
    fun `OCR抖动同题视为同一题干`() {
        // 真机同页两帧 OCR 存在简繁/标点抖动（「己答/已答」「, /，」），归一化后不应打断计数
        val s = FlowPolicy.NoQuestionStall(limit = 3)
        val a = s.record(TextNormalizer.normalize("28.构成（）级重大危险源，罐区"))
        val b = s.record(TextNormalizer.normalize("28.构成（）级重大危险源,罐区"))
        assertEquals(1, a)
        assertEquals(2, b)
    }

    @Test
    fun `reset清零`() {
        val s = FlowPolicy.NoQuestionStall(limit = 2)
        s.record("x")
        s.reset()
        assertEquals(1, s.record("x"))
        assertFalse(s.reached())
    }

    @Test
    fun `默认上限为8轮`() {
        val s = FlowPolicy.NoQuestionStall()
        repeat(7) { s.record("x") }
        assertFalse("7 轮不触发（给页面加载留缓冲）", s.reached())
        s.record("x")
        assertTrue("第 8 轮触发", s.reached())
    }
}
