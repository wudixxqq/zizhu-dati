package com.local.quizassist

import com.local.quizassist.engine.OcrScreenParser
import com.local.quizassist.engine.OcrTextCleaner
import com.local.quizassist.engine.model.Point
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 多选题「方框复选框 + 字母被 OCR 吞掉」的选项解析回归。
 *
 * 真机证据（2026-11-27 xaga，第 66 题「现场急救的管理原则有:()」）：
 *   屏幕显示 5 个选项（A安全原则 B争取时间原则 C生命支持原则 D无危害原则 E寻求帮助原则）
 *   ML Kit 输出：□A.安全原则 / □B.争取时间原则 / **□.生命支持原则**（C 丢失）/ 口D. / 无危害原则 / 口E.寻求帮助原则
 *   → 「□.生命支持原则」不匹配字母标签 → 该选项被丢弃
 *   → 题库答案「生命支持原则」在屏幕选项里找不到 → 报「屏幕未找到答案文字」
 */
class CheckboxOptionParseTest {

    private fun line(text: String, x: Int, y: Int) =
        OcrScreenParser.OcrLine(text, Point(x, y))

    /**
     * 真实管线里，识别层会先做 [OcrTextCleaner.stripLeadingDecoration]（剥掉行首圆圈/方框噪声），
     * 测试要复现这一步，否则解析器看到的是未清洗的原始行。
     */
    private fun cleaned(text: String, x: Int, y: Int) =
        line(OcrTextCleaner.stripLeadingDecoration(text), x, y)

    /** 真机原始 OCR 行（顺序即 ML Kit 返回顺序） */
    private val frame = listOf(
        cleaned("66.现场急救的管理原则有:()", 384, 683),
        cleaned("□A.安全原则", 248, 766),
        cleaned("□B.争取时间原则", 297, 868),
        cleaned("□.生命支持原则", 300, 971),      // ← 字母 C 被吞（清洗剥不掉，因为它没有字母）
        cleaned("口D.", 145, 1069),              // ← 方框被误识为「口」→ 清洗后为 "D."
        cleaned("无危害原则", 343, 1067),         // ← 正文单独一行
        cleaned("口E.寻求帮助原则", 296, 1165)
    )

    @Test
    fun `字母被吞的复选框行仍应解析为选项`() {
        val snap = OcrScreenParser.parse(frame)!!
        val texts = snap.options.map { it.text }
        assertTrue("选项应包含 生命支持原则，实际=$texts", texts.contains("生命支持原则"))
        assertEquals(5, snap.options.size)
    }

    @Test
    fun `五个选项齐全时能命中题库答案`() {
        val snap = OcrScreenParser.parse(frame)!!
        // 题库答案「生命支持原则」应在选项里
        val idx = snap.options.indexOfFirst { it.text == "生命支持原则" }
        assertTrue("应能定位到答案选项", idx >= 0)
    }

    @Test
    fun `方框独立成行时下一条裸文字按选项收`() {
        val snap = OcrScreenParser.parse(
            listOf(
                cleaned("1.测试题干", 300, 400),
                cleaned("□.", 145, 500),
                cleaned("生命支持原则", 343, 520),
                cleaned("下一题", 800, 700)
            )
        )!!
        assertTrue(
            "独立方框行后的裸文字应作为选项，实际=${snap.options.map { it.text }}",
            snap.options.any { it.text == "生命支持原则" }
        )
    }

    @Test
    fun `普通题干行不会被误当成选项`() {
        val snap = OcrScreenParser.parse(
            listOf(
                cleaned("66.现场急救的管理原则有:()", 384, 683),
                cleaned("A.安全原则", 248, 766),
                cleaned("下一题", 800, 700)
            )
        )!!
        assertEquals(1, snap.options.size)
        assertEquals("安全原则", snap.options[0].text)
    }
}
