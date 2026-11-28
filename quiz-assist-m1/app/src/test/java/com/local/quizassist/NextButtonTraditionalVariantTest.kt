package com.local.quizassist

import com.local.quizassist.core.TextNormalizer
import com.local.quizassist.core.TraditionalSimplified
import com.local.quizassist.engine.FlowPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * 2026-11-27 真机问题回归：「识别偶尔成功、点下一题报错」。
 *
 * 真机证据：ML Kit 对同一页面的不同帧，会把「下一题」输出成繁体「下一題」(U+984C)，
 * 且对同一张图稳定复现。解析器按简体关键词匹配 → 找不到按钮 → 没有点击 → 暂停。
 */
class NextButtonTraditionalVariantTest {

    @Test
    fun `OCR 输出繁体按钮文字可归一化为简体`() {
        assertEquals("下一题", TraditionalSimplified.convert("下一題"))
        assertEquals("提交试卷", TraditionalSimplified.convert("提交試卷"))
        assertEquals("确认提交", TraditionalSimplified.convert("確認提交"))
        assertEquals("继续", TraditionalSimplified.convert("繼續"))
        assertEquals("暂停", TraditionalSimplified.convert("暫停"))
        assertEquals("已检测到题目变化", TraditionalSimplified.convert("已檢測到題目變化"))
    }

    @Test
    fun `归一化后繁简按钮文字相等`() {
        assertEquals(
            TextNormalizer.normalize("下一题"),
            TextNormalizer.normalize("下一題")
        )
        assertEquals(
            TextNormalizer.normalize("提交试卷"),
            TextNormalizer.normalize("提交試卷")
        )
    }

    @Test
    fun `翻页失败原因区分没点与点了没变`() {
        val notFound = FlowPolicy.turnPauseReason(FlowPolicy.TurnOutcome.BUTTON_NOT_FOUND)
        val notChanged = FlowPolicy.turnPauseReason(FlowPolicy.TurnOutcome.CLICKED_BUT_NOT_CHANGED)

        // 旧提示对两种情况都说"已点下一题"，误导排查
        assertEquals(false, notFound.contains("已点"))
        assertEquals(true, notFound.contains("没有点击"))
        assertEquals(true, notChanged.contains("已点"))
        assertNotEquals(notFound, notChanged)
        assertEquals("", FlowPolicy.turnPauseReason(FlowPolicy.TurnOutcome.TURNED))
    }
}
