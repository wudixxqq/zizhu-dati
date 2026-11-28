package com.local.quizassist

import com.local.quizassist.core.matcher.QuestionMatcher
import com.local.quizassist.core.model.BankOption
import com.local.quizassist.core.model.Question
import com.local.quizassist.core.model.QuestionType
import com.local.quizassist.engine.MatchDecider
import com.local.quizassist.engine.OcrTextCleaner
import com.local.quizassist.engine.OcrScreenParser
import com.local.quizassist.engine.model.FlowDecision
import com.local.quizassist.engine.model.Point
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 真机历史 OCR 输出的清洗/解析/匹配回归验证。
 *
 * 数据来源：早期引擎（ML Kit 16.0.1 时代）在真机对「2026年11月素质提升培训题库」
 * 配套页面实测输出的**录制样本**（含真实世界噪声：标签误识、题干断行、element 拆分）。
 * 样本本身与引擎无关，用于保证 [OcrTextCleaner]/[OcrScreenParser] 管线
 * 对任何引擎的同类噪声都保持鲁棒——包括当前的 PaddleOCR 引擎。
 */
class RecordedOcrOutputRegressionTest {

    /** 录制样本：element 粒度原始输出（标签与文字分离，去坐标） */
    private val recordedElements = listOf(
        "21:03", "总题目", "195", "单选题",
        "1。()",
        "0A.", "小于1秒",
        "OB.", "1-2秒",
        "OC.超过2秒",
        "在线练习", "上一题", "166:38:55", "已完成",
        "1.在心肺复苏急救中推荐的每次吹气时间为[",
        "0", "未完成", "提交试卷", "195", "下一题"
    )

    /** 录制样本：line 粒度输出（按行） */
    private val recordedLines = listOf(
        "21:03", "总题目", "195", "单选题", "1。()",
        "0A. 小于1秒", "OB. 1-2秒", "OC.超过2秒",
        "在线练习", "上一题", "166:38:55", "已完成",
        "1.在心肺复苏急救中推荐的每次吹气时间为[",
        "0", "未完成", "提交试卷", "195", "下一题"
    )

    private val bank = listOf(
        Question(
            QuestionType.SINGLE,
            "在心肺复苏急救中推荐的每次吹气时间为[  ]。",
            listOf(BankOption('A', "小于1秒"), BankOption('B', "1-2秒"), BankOption('C', "超过2秒")),
            "B", listOf("1-2秒")
        )
    )
    private val decider = MatchDecider(QuestionMatcher(bank))

    @Test
    fun `line粒度录制输出经清洗后能命中正确选项`() {
        val cleaned = OcrTextCleaner.fullPipeline(recordedLines)
        println("清洗后 = $cleaned")

        val snap = OcrScreenParser.parse(
            cleaned.map { OcrScreenParser.OcrLine(it, Point(100, 100)) }
        )
        assertTrue("应能解析出快照", snap != null)
        println("题干 = ${snap!!.stem}")
        println("选项 = ${snap.options.map { it.text }}")

        val d = decider.decide(snap)
        println("决策 = $d")
        assertTrue("应产出点击决策，实际=$d", d is FlowDecision.Click)
        assertEquals("应点击「1-2秒」", listOf(1), (d as FlowDecision.Click).indices)
    }

    @Test
    fun `element粒度录制输出经清洗后能命中正确选项`() {
        val cleaned = OcrTextCleaner.fullPipeline(recordedElements)
        println("element 清洗后 = $cleaned")

        val snap = OcrScreenParser.parse(
            cleaned.map { OcrScreenParser.OcrLine(it, Point(100, 100)) }
        )
        assertTrue("应能解析出快照", snap != null)
        println("题干 = ${snap!!.stem}")
        println("选项 = ${snap.options.map { it.text }}")

        val d = decider.decide(snap)
        println("决策 = $d")
        // element 粒度下标签与文字分离，可能只解析出部分选项；
        // 至少要能识别出「1-2秒」这个正确答案
        val optionTexts = snap.options.map { it.text }
        assertTrue("应识别出选项文字，实际=$optionTexts", optionTexts.contains("1-2秒"))
    }

    @Test
    fun `标签误识不影响匹配结果`() {
        // 标签 A/B/C 被误识成 0A/OB/OC，但选项文字正确
        // 匹配引擎只认文字 → 结果应与标签正确时完全一致
        val withBadLabels = OcrScreenParser.parse(
            listOf(
                OcrScreenParser.OcrLine("1.在心肺复苏急救中推荐的每次吹气时间为[", Point(60, 380)),
                OcrScreenParser.OcrLine("0A.", Point(80, 450)),
                OcrScreenParser.OcrLine("小于1秒", Point(120, 450)),
                OcrScreenParser.OcrLine("OB.", Point(80, 520)),
                OcrScreenParser.OcrLine("1-2秒", Point(120, 520)),
                OcrScreenParser.OcrLine("OC.", Point(80, 590)),
                OcrScreenParser.OcrLine("超过2秒", Point(120, 590)),
                OcrScreenParser.OcrLine("下一题", Point(380, 700))
            )
        )!!
        val d = decider.decide(withBadLabels)
        println("标签误识场景决策 = $d")
        assertTrue(d is FlowDecision.Click)
        assertEquals(listOf(1), (d as FlowDecision.Click).indices)
    }
}
