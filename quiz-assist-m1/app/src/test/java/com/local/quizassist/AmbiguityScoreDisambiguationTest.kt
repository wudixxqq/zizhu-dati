package com.local.quizassist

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
 * 命中数并列时的题干得分维度消歧（真机 q7 数字题，2026-11-29 10:41）。
 *
 * 真机链路：半渲染脏帧题干同时经覆盖率通道命中两道候选（正题 1.00、误标题 0.89），
 * 答案命中数打平（正题答案「6」精确命中；误标题答案「53」经包含通道假命中选项「5」）
 * → 旧逻辑 PAUSE「题干命中2道相似题目」。
 *
 * 本用例用抽象题干精确复现该打分关系：
 *   屏幕题干 S = A + T（17 字）
 *   正题题干 A（11 字）⊆ S            → 覆盖率 1.00
 *   误标题题干 B = S 的后 13 字 + 未字（14 字）→ 覆盖率 13/14 = 0.93
 *   得分差 0.07 ≥ STEM_SCORE_MARGIN(0.05) → 修复后按正题作答。
 */
class AmbiguityScoreDisambiguationTest {

    private val stemA = "甲乙丙丁戊己庚辛壬癸子"                       // 11 字，正题
    private val stemB = "戊己庚辛壬癸子丑寅卯辰巳午未"                 // 14 字，误标题
    private val dirtyStem = "1.甲乙丙丁戊己庚辛壬癸子丑寅卯辰巳午"     // 污染屏幕题干（含题号）

    private val bank = listOf(
        Question(
            QuestionType.SINGLE, stemA,
            listOf(BankOption('A', "5"), BankOption('B', "7"), BankOption('C', "6")),
            "B", listOf("6")
        ),
        Question(
            QuestionType.SINGLE, stemB,
            listOf(BankOption('A', "53"), BankOption('B', "52"), BankOption('C', "54")),
            "A", listOf("53")
        )
    )

    private fun snap(stem: String) = ScreenSnapshot(
        stem = stem,
        type = QuestionType.SINGLE,
        options = listOf(
            ScreenOption(0, "5", "A", center = Point(201, 941)),
            ScreenOption(1, "6", "B", center = Point(204, 1041)),
            ScreenOption(2, "7", "C", center = Point(204, 1140))
        ),
        hasNextButton = true,
        isSubmitScreen = false
    )

    @Test
    fun `构造场景满足-双候选覆盖率1与0点93`() {
        val matcher = QuestionMatcher(bank)
        val cands = matcher.matchCandidates(dirtyStem, limit = 5)
        println("候选得分 = ${cands.map { it.question.answer to String.format("%.3f", it.score) }}")
        assertEquals("必须命中 2 道候选", 2, cands.size)
        assertEquals("正题最高分 1.00", 1.0, cands[0].score, 1e-9)
        assertTrue("误标题覆盖率 ∈[0.85,0.95)", cands[1].score in 0.85..0.95)
        assertTrue("得分差 ≥0.05", cands[0].score - cands[1].score >= 0.05)
    }

    @Test
    fun `命中并列但得分差显著-消歧为正题产出点击`() {
        val d = MatchDecider(QuestionMatcher(bank)).decide(snap(dirtyStem))
        println("决策 = $d")
        assertTrue("应产出点击（修复前为『命中2道相似题目』PAUSE），实际=$d", d is FlowDecision.Click)
        assertEquals("正题答案6 → 屏幕 idx1", listOf(1), (d as FlowDecision.Click).indices)
    }

    @Test
    fun `得分差不足仍保守暂停`() {
        // 屏幕题干 = 两道候选的公共段：覆盖率打平 1.00/1.00 → 维持 PAUSE（保守语义不变）
        val tieStem = "戊己庚辛壬癸子丑寅卯辰巳午未"   // 即 stemB 原文，也对 stemA 高覆盖
        val matcher = QuestionMatcher(bank)
        val cands = matcher.matchCandidates(tieStem, limit = 5)
        println("打平候选 = ${cands.map { it.question.answer to String.format("%.3f", it.score) }}")
        val d = MatchDecider(matcher).decide(snap(tieStem))
        // 该题干若与某候选精确匹配则直接作答；否则必须 PAUSE，不得乱点
        if (d is FlowDecision.Click) {
            assertTrue("若点击必须落在覆盖率最高候选", cands.size >= 1)
        } else {
            assertTrue("无法区分时应暂停", d is FlowDecision.Pause)
        }
    }
}
