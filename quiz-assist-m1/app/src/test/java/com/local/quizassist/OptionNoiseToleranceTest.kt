package com.local.quizassist

import com.local.quizassist.core.answer.ScreenOptionMatcher
import com.local.quizassist.core.model.QuestionType
import com.local.quizassist.engine.DefenseCounters
import com.local.quizassist.engine.OcrScreenParser
import com.local.quizassist.engine.model.Point
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 优化项6（题干匹配 v3.0）：选项 OCR 噪声容错增强。
 * 1. ScreenOptionMatcher 新增「编辑距离≤1 且长度≥4 且全屏幕唯一命中」的单字容错通道；
 * 2. OcrScreenParser 补括号标签形态剥离（（A）/(B)/[C]）。
 */
class OptionNoiseToleranceTest {

    @Test
    fun `单字容错-唯一编辑距离命中且既有模糊档因分差不足放弃时兜底`() {
        DefenseCounters.reset()
        // 答案「安全出口」(4字)：
        //  选项1「安全出囗」：主档 LCS 3/4=0.75 <0.80 失败；模糊档 aligned 0.75
        //  选项2「安个出口X」：模糊档 aligned 3/5=0.60，与选项1分差 0.15 <0.20 → 模糊档放弃
        //  编辑距离档：选项1 距离=1 唯一命中（选项2 距离=2 不合格）→ 采纳
        val r = ScreenOptionMatcher.match(
            QuestionType.SINGLE,
            listOf("安全出口"),
            listOf("安全出囗", "安个出口X", "温度正常")
        )
        assertTrue("应经单字容错唯一命中，实际=$r", r.isComplete)
        assertEquals(listOf(0), r.optionIndices)
        assertEquals(1, DefenseCounters.optionEditRescue.get())
        DefenseCounters.reset()
    }

    @Test
    fun `单字容错-同时模糊命中两个选项判歧义不采纳`() {
        DefenseCounters.reset()
        // 「安全出囗」「安全出回」都与答案编辑距离 1 → 非唯一 → 保守不匹配（上层 Pause）
        val r = ScreenOptionMatcher.match(
            QuestionType.SINGLE,
            listOf("安全出口"),
            listOf("安全出囗", "安全出回", "温度正常")
        )
        assertTrue("双命中必须判歧义不采纳，实际=$r", !r.isComplete)
        assertEquals(listOf("安全出口"), r.unmatchedAnswers)
        assertEquals(0, DefenseCounters.optionEditRescue.get())
        DefenseCounters.reset()
    }

    @Test
    fun `单字容错-短于4字不启用避免对错类误配`() {
        // 「出口」vs「回口」距离1但长度不足 → 不启用（判断题「对/错」类保护）
        val r = ScreenOptionMatcher.match(
            QuestionType.SINGLE,
            listOf("出口"),
            listOf("回口", "入口")
        )
        assertTrue("短串不得走单字容错，实际=$r", !r.isComplete)
    }

    @Test
    fun `括号标签形态剥离-行内与独立块`() {
        val lines = listOf(
            OcrScreenParser.OcrLine("1.该阀门的响应时间为", Point(60, 380)),
            OcrScreenParser.OcrLine("（A）小于1秒", Point(80, 450)),
            OcrScreenParser.OcrLine("(B) 1-2秒", Point(80, 520)),
            OcrScreenParser.OcrLine("[C]超过2秒", Point(80, 590)),
            OcrScreenParser.OcrLine("（D）", Point(80, 660)),
            OcrScreenParser.OcrLine("3-5秒", Point(120, 662)),
            OcrScreenParser.OcrLine("上一题", Point(120, 760)),
            OcrScreenParser.OcrLine("提交试卷", Point(250, 760)),
            OcrScreenParser.OcrLine("下一题", Point(380, 760))
        )
        val snap = OcrScreenParser.parse(lines)
        assertTrue("应解析出快照", snap != null)
        val opts = snap!!.options
        assertEquals(4, opts.size)
        // 字母必须被剥离，正文不得混入 a/b/c/d
        assertEquals(listOf("A", "B", "C", "D"), opts.map { it.label })
        assertEquals("小于1秒", opts[0].text)
        assertEquals("1-2秒", opts[1].text)
        assertEquals("超过2秒", opts[2].text)
        assertEquals("3-5秒", opts[3].text)
    }
}
