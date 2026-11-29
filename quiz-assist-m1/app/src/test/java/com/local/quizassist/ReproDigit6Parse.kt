package com.local.quizassist

import com.local.quizassist.engine.OcrScreenParser
import com.local.quizassist.engine.model.Point
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 数字选项解析回归（真机 10:25 数字6漏找排查取证帧）。
 *
 * 结论性证据：完全渲染帧的 OCR 行（含 A.5/B.6/C.7）解析必须产出 4 选项——
 * 解析规则对「题干续行伪选项 + 单数字选项」组合是健壮的；
 * 该轮 PAUSE 的根因不在解析/匹配，而是选项区异步渲染时序（见 FlowPolicy 自愈重试）。
 */
class ReproDigit6Parse {
    private fun l(t: String, x: Int, y: Int) = OcrScreenParser.OcrLine(t, Point(x, y))

    @Test
    fun `渲染完整帧-数字6必须解析为选项`() {
        val lines = listOf(
            l("10:253", 124, 66), l("494", 955, 68),
            l("在线练习", 537, 163), l("00:25:17", 539, 320),
            l("总题目", 192, 397), l("已完成", 542, 397), l("未完成", 886, 397),
            l("60", 192, 454), l("54", 888, 455), l("6", 538, 456),
            l("单选题", 105, 623),
            l("7.异常工况现场处置时，同一装置区内超过（", 528, 686),
            l("）人或无关人员进入处置现场，属于《化工和", 532, 744),
            l("危险化学品生产经营企业重大生产安全事故隐", 532, 800),
            l("患判定准则》中规定的重大事故隐患判定情形", 532, 857),
            l("A.5", 201, 941),
            l("B.6", 204, 1041),
            l("C.7", 204, 1140),
            l("提交试卷", 545, 1395), l("题", 330, 1396), l("下一题", 807, 1396)
        )
        val snap = OcrScreenParser.parse(lines)!!
        assertEquals("解析应产出 4 选项（长文+5+6+7）", 4, snap.options.size)
        assertEquals("数字6必须落位 idx2", "6", snap.options[2].text)
        org.junit.Assert.assertTrue(
            "答案6应能匹配到选项6",
            com.local.quizassist.core.answer.ScreenOptionMatcher.match(
                com.local.quizassist.core.model.QuestionType.SINGLE, listOf("6"), snap.optionTexts
            ).isComplete
        )
    }
}
