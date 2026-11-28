package com.local.quizassist

import com.local.quizassist.core.answer.ScreenOptionMatcher
import com.local.quizassist.core.matcher.QuestionMatcher
import com.local.quizassist.core.model.BankOption
import com.local.quizassist.core.model.Question
import com.local.quizassist.core.model.QuestionType
import com.local.quizassist.engine.MatchDecider
import com.local.quizassist.engine.model.FlowDecision
import com.local.quizassist.engine.model.Point
import com.local.quizassist.engine.model.ScreenOption
import com.local.quizassist.engine.model.ScreenSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 中文数字↔数字等价打分（真机 q28，2026-11-28 13:23）。
 *
 * 超短稀疏选项（灰色「一」「二」「一、二」）rec 形近误读：
 * 「一、二」→「1」、「一」→「—」；det 框完整、ROI 放大档无法提升 rec 分辨率
 * （输入高度固定 48px），故在匹配层消化：仅「纯数字表达式」短串参与等价，
 * 长文/混排文字（如「二RB」「统一协调」）不转换，防误伤。
 */
class CnNumeralEquivalenceTest {

    @Test
    fun `q28场景-答案一二命中误读为1的选项`() {
        // 运行时真实选项：idx0 为 A 行正文+B 行标签并框污染「二RB」，idx1「—」，idx2「1」
        val r = ScreenOptionMatcher.match(
            QuestionType.SINGLE, listOf("一、二"), listOf("二RB", "—", "1")
        )
        assertTrue("应完整匹配", r.isComplete)
        assertEquals("应落在 C 行（误读 1）", listOf(2), r.optionIndices)
    }

    @Test
    fun `双向等价-中文答案对数字选项与反向`() {
        assertEquals(listOf(1), ScreenOptionMatcher.match(
            QuestionType.SINGLE, listOf("三"), listOf("8", "3", "5")
        ).optionIndices)
        assertEquals(listOf(0), ScreenOptionMatcher.match(
            QuestionType.SINGLE, listOf("4"), listOf("四", "八")
        ).optionIndices)
    }

    @Test
    fun `原文精确匹配优先于等价`() {
        // 屏幕同时有「一」与「1」时，答案「一」必须落原文选项（等价不改变既有优先级）
        val r = ScreenOptionMatcher.match(QuestionType.SINGLE, listOf("一"), listOf("一", "1"))
        assertEquals(listOf(0), r.optionIndices)
    }

    @Test
    fun `混排文字不参与等价`() {
        // 「二RB」含字母 → 不转换；与「一、二」仅 LCS=0.33 不达阈值 → 必须保持未匹配
        val r = ScreenOptionMatcher.match(QuestionType.SINGLE, listOf("一、二"), listOf("二RB"))
        assertTrue("不得硬凑", !r.isComplete)
    }

    @Test
    fun `长文含一字不走等价通道`() {
        // 「统一协调」含「一」但非纯数字表达式 → 等价层不转换；
        // 该误读本就由既有模糊兜底救回（0.75 档），断言分数停留模糊档、未进包含档(≥0.9)
        val r = ScreenOptionMatcher.match(
            QuestionType.SINGLE, listOf("统一协调"), listOf("统1协调")
        )
        assertTrue("模糊兜底照常救回", r.isComplete)
        assertTrue(
            "等价通道未生效（分数应为模糊档）",
            r.matches.first().score < 0.9
        )
    }

    @Test
    fun `端到端-q28产出点击C而非暂停`() {
        val bank = listOf(
            Question(
                QuestionType.SINGLE,
                "28.构成（）级重大危险源危险化学品罐区各储罐进、出液相物料管道未实现紧急切断功能或功能失效",
                listOf(BankOption('A', "二"), BankOption('B', "一"), BankOption('C', "一、二")),
                "C", listOf("一、二")
            )
        )
        val snap = ScreenSnapshot(
            stem = "28.构成（）级重大危险源危险化学品罐区各储罐进、出液相物料管道未实现紧急切断功能或功能失效",
            type = QuestionType.SINGLE,
            options = listOf(
                ScreenOption(0, "二RB", "A", center = Point(193, 999)),
                ScreenOption(1, "—", "B", center = Point(205, 1094)),
                ScreenOption(2, "1", "C", center = Point(192, 1194))
            ),
            hasNextButton = true,
            isSubmitScreen = false
        )
        val d = MatchDecider(QuestionMatcher(bank)).decide(snap)
        println("q28 端到端决策 = $d")
        assertTrue("应产出点击（修复前为『屏幕未找到答案文字』PAUSE），实际=$d", d is FlowDecision.Click)
        assertEquals(listOf(2), (d as FlowDecision.Click).indices)
    }
}
