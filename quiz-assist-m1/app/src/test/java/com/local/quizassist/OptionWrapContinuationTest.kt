package com.local.quizassist

import com.local.quizassist.core.answer.ScreenOptionMatcher
import com.local.quizassist.core.model.QuestionType
import com.local.quizassist.engine.OcrScreenParser
import com.local.quizassist.engine.OcrTextCleaner
import com.local.quizassist.engine.model.Point
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 选项正文折行（第二行另起元素）的合并回归。
 *
 * 真机证据（2026-11-27，第 74 题「危险化学品生产经营单位安全生产费用提取标准为()」）：
 *   门A.营业收入超过10亿元的部都分,按照@521,826
 *   0.2%提取@153,925                 ← A 的续行
 *   门B.@139,1021 / 营业收入不超过1000万元的,按照4%@644,1021 / 提取@94,1123
 *   □C.@147,1224 / 营业收入超过1000万元至1亿元的部@612,1224 / |分,接照2%提取@228,1322
 *   □D.@147,1423 / 营业收入超过1亿元至10亿元的部分,@614,1423 / 接服0.5%提取@203,1519
 * 之前只取首行 → 选项文字不完整 → 题库答案匹配不上。
 */
class OptionWrapContinuationTest {

    private fun line(raw: String, x: Int, y: Int) =
        OcrScreenParser.OcrLine(OcrTextCleaner.stripLeadingDecoration(raw), Point(x, y))

    /** 真机原始 OCR 行（顺序即 ML Kit 返回顺序） */
    private val frame = listOf(
        line("74.危险化学品生产经营单位安全生产费用堤取", 547, 684),
        line("标准为()", 152, 743),
        line("门A.营业收入超过10亿元的部都分,按照", 521, 826),
        line("0.2%提取", 153, 925),
        line("门B.", 139, 1021),
        line("营业收入不超过1000万元的,按照4%", 644, 1021),
        line("提取", 94, 1123),
        line("□C.", 147, 1224),
        line("营业收入超过1000万元至1亿元的部", 612, 1224),
        line("|分,接照2%提取", 228, 1322),
        line("□D.", 147, 1423),
        line("营业收入超过1亿元至10亿元的部分,", 614, 1423),
        line("接服0.5%提取", 203, 1519),
        line("上一题", 288, 1776),
        line("提交试卷", 545, 1777),
        line("下一题", 802, 1777)
    )

    @Test
    fun `折行的续行应合并回原选项`() {
        val snap = OcrScreenParser.parse(frame)!!
        println("解析出的选项=" + snap.options.map { "${it.label}:${it.text}" })
        println("题干=" + snap.stem)
        assertEquals("应解析出 4 个选项，实际=${snap.options.map { it.text }}", 4, snap.options.size)
        assertTrue(
            "A 选项应包含续行「0.2%提取」",
            snap.options[0].text.contains("0.2%提取")
        )
        assertTrue("B 选项应包含续行「提取」", snap.options[1].text.contains("提取"))
        assertTrue("C 选项应包含续行「按照2%提取」", snap.options[2].text.contains("2%提取"))
        assertTrue("D 选项应包含续行「0.5%提取」", snap.options[3].text.contains("0.5%提取"))
    }

    @Test
    fun `合并后的选项能与题库答案匹配`() {
        val snap = OcrScreenParser.parse(frame)!!
        val r = ScreenOptionMatcher.match(
            QuestionType.MULTIPLE,
            listOf("营业收入超过10亿元的部分，按照0.2%提取"),
            snap.options.map { it.text }
        )
        assertTrue("合并后应能匹配到 A，实际未匹配=${r.unmatchedAnswers}", r.isComplete)
        assertEquals(listOf(0), r.optionIndices)
    }

    @Test
    fun `MLKit乱序返回时也能正确合并`() {
        // 真机实测的元素顺序（续行排在选项本体之前）
        val jumbled = listOf(
            line("0.2%提取", 153, 925),
            line("提取", 94, 1123),
            line("|分,接照2%提取", 228, 1322),
            line("74.危险化学品生产经营单位安全生产费用堤取", 547, 684),
            line("|标准为()", 152, 743),
            line("门A.营业收入超过10亿元的部都分,按照", 521, 826),
            line("接服0.5%提取", 203, 1519),
            line("门B. 营业收入不超过1000万元的,按照4%", 644, 1021),
            line("□C. 营业收入超过1000万元至1亿元的部", 612, 1224),
            line("□D. 营业收入超过1亿元至10亿元的部分,", 614, 1423),
            line("下一题", 802, 1777)
        )
        val snap = OcrScreenParser.parse(jumbled)!!
        println("乱序解析结果=" + snap.options.map { "${it.label}:${it.text}" })
        assertEquals(4, snap.options.size)
        assertTrue("A 应含 0.2%提取", snap.options[0].text.contains("0.2%提取"))
        assertTrue("B 应含 提取", snap.options[1].text.contains("提取"))
        assertTrue("C 应含 2%提取", snap.options[2].text.contains("2%提取"))
        assertTrue("D 应含 0.5%提取", snap.options[3].text.contains("0.5%提取"))
    }

    @Test
    fun `续行不会吞掉题干`() {
        val snap = OcrScreenParser.parse(frame)!!
        assertTrue("题干应保持完整", snap.stem.contains("安全生产费用"))
        assertTrue("续行不应污染题干", !snap.stem.contains("0.2%提取"))
    }
}
