package com.local.quizassist

import com.local.quizassist.engine.AnswerPreview
import com.local.quizassist.engine.model.FlowDecision
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 悬浮窗答案预览文案回归（2026-11-29 实时显示方案）。
 *
 * 核心契约：任何决策都能映射到明确文案；CLICK 优先字母、判断题用文字、
 * 无数据兜底「识别中」——保证面板永远不会带着上一题答案进入新题。
 */
class AnswerPreviewTest {

    @Test
    fun `多选点击显示字母分隔`() {
        val d = FlowDecision.Click(
            indices = listOf(0, 1, 2, 3), stem = "s", score = 1.0,
            answerTexts = listOf("休息室", "巡检室", "外操室", "办公室"), letters = "ABCD"
        )
        assertEquals("A/B/C/D", AnswerPreview.from(d))
    }

    @Test
    fun `单选点击显示单个字母`() {
        val d = FlowDecision.Click(
            indices = listOf(1), stem = "s", score = 1.0,
            answerTexts = listOf("1-2秒"), letters = "B"
        )
        assertEquals("B", AnswerPreview.from(d))
    }

    @Test
    fun `判断题点击显示对错文字而非字母`() {
        val d = FlowDecision.Click(
            indices = listOf(0), stem = "s", score = 1.0,
            answerTexts = listOf("正确"), letters = "A"
        )
        assertEquals("正确", AnswerPreview.from(d))
    }

    @Test
    fun `字母缺失回退答案文字`() {
        val d = FlowDecision.Click(
            indices = listOf(0), stem = "s", score = 1.0,
            answerTexts = listOf("2026.9.30"), letters = ""
        )
        assertEquals("2026.9.30", AnswerPreview.from(d))
    }

    @Test
    fun `未收录与歧义与无题目各有明确文案`() {
        assertEquals(AnswerPreview.UNMATCHED, AnswerPreview.from(FlowDecision.Skip))
        assertEquals(AnswerPreview.MANUAL, AnswerPreview.from(FlowDecision.Pause("r", emptyList())))
        assertEquals(AnswerPreview.PENDING, AnswerPreview.from(FlowDecision.NoQuestion))
        assertEquals(AnswerPreview.PENDING, AnswerPreview.from(FlowDecision.StopAtSubmit))
    }

    @Test
    fun `点击决策无任何答案数据时兜底识别中不显示空白`() {
        val d = FlowDecision.Click(indices = emptyList(), stem = "s", score = 0.0)
        assertEquals(AnswerPreview.PENDING, AnswerPreview.from(d))
    }
}
