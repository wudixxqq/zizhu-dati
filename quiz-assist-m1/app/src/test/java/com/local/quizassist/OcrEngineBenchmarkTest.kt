package com.local.quizassist

import com.local.quizassist.core.TextNormalizer
import com.local.quizassist.core.matcher.QuestionMatcher
import com.local.quizassist.core.model.BankOption
import com.local.quizassist.core.model.Question
import com.local.quizassist.core.model.QuestionType
import com.local.quizassist.engine.MatchDecider
import com.local.quizassist.engine.NodeScreenParser
import com.local.quizassist.engine.OcrTextCleaner
import com.local.quizassist.engine.model.FlowDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * OCR 引擎选型基准：用各引擎在**同一张真实截图**上的实际输出，
 * 验证「识别文本 → 解析 → 匹配 → 点击决策」链路是否可用。
 *
 * 数据来源：Tesseract 5.5 chi_sim 对真实截图的实测输出（preserve_interword_spaces=1）。
 * 该输出包含真实世界的噪声：字母大小写误识、单选圆圈被当文字、行尾噪声。
 */
class OcrEngineBenchmarkTest {

    /** Tesseract chi_sim 实测输出（含真实噪声） */
    private val tesseractRaw = listOf(
        "21:03                        伯 D",
        "<            在线练习      . @",
        "166:38:55",
        "总题目       已完成       未完成",
        "195          0         195",
        "单选题",
        "1.在心肺复苏急救中推荐的每次吹气 时间为 [",
        "] 。 ( )",
        "G〇O A. 小于1秒",
        "〇 B. 1-2秒",
        "〇 c. 超过2秒",
        "Eo5 c c2"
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
    fun `Tesseract原始输出含噪声需清洗`() {
        // 记录事实：原始输出无法直接使用（圆圈噪声、字母大小写、题干断行）
        val snap = NodeScreenParser.parse(tesseractRaw)
        assertTrue("应能解析出快照", snap != null)
        // 题干被 [ ] 断成两行 → 需要拼接
        println("原始解析题干 = ${snap!!.stem}")
        println("原始解析选项 = ${snap.options.map { it.text }}")
        println("原始解析标签 = ${snap.options.map { it.label }}")
        // 关键回归：状态栏时间「21:03」不能被当成题号
        assertTrue("题干不应是状态栏时间", !snap.stem.startsWith("21:03"))
    }

    @Test
    fun `Tesseract输出经清洗后可正确决策`() {
        // 清洗策略（OcrTextCleaner，引擎无关）：
        // 1) 过滤符号噪声行（○ / G〇O / Eo5 c c2）
        // 2) 剥离行首圆圈装饰符
        // 3) 合并中文单字空格
        // 4) 归一化选项字母大小写
        val cleaned = OcrTextCleaner.clean(tesseractRaw).let { OcrTextCleaner.normalizeOptionLabels(it) }
        println("清洗后行 = $cleaned")
        val snap = NodeScreenParser.parse(cleaned)
        assertTrue("清洗后应能解析", snap != null)

        val d = decider.decide(snap!!)
        println("清洗后题干 = ${snap.stem}")
        println("清洗后选项 = ${snap.options.map { it.text }}")
        println("决策 = $d")

        assertTrue("应产出点击决策，实际=$d", d is FlowDecision.Click)
        assertEquals("应点击 1-2秒", listOf(1), (d as FlowDecision.Click).indices)
    }
}
