package com.local.quizassist

import com.local.quizassist.core.matcher.QuestionMatcher
import com.local.quizassist.core.model.BankOption
import com.local.quizassist.core.model.Question
import com.local.quizassist.core.model.QuestionType
import com.local.quizassist.engine.MatchDecider
import com.local.quizassist.engine.OcrScreenParser
import com.local.quizassist.engine.model.FlowDecision
import com.local.quizassist.engine.model.Point
import com.local.quizassist.engine.model.ScreenOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P0 回归（docs/option-conflict-investigation.md）：内嵌选项标签拆分。
 *
 * 真机 q69：B 选项折行尾「”」与 C 首行被 DB 并框成 `]C.快开门式…`，
 * 若不拆分则 C 被吞进 B → 两个答案命中同一屏幕选项 → conflict PAUSE。
 */
class OptionLabelSplitTest {

    private fun line(t: String, x: Int, y: Int) = OcrScreenParser.OcrLine(t, Point(x, y))

    // ---------- 拆分函数单元 ----------

    @Test
    fun `形态1-标点开头加新标签拆分`() {
        val segs = OcrScreenParser.splitEmbeddedOptionLabels("]C.快开门式压力容器的快开安全保护联锁")!!
        assertEquals(2, segs.size)
        assertEquals("]", segs[0])
        assertEquals("C.快开门式压力容器的快开安全保护联锁", segs[1])
    }

    @Test
    fun `形态2-行内相邻字母序标签拆分`() {
        val segs = OcrScreenParser.splitEmbeddedOptionLabels("B.争取时间原则C.生命支持原则")!!
        assertEquals(listOf("B.争取时间原则", "C.生命支持原则"), segs)
    }

    @Test
    fun `正常行不误拆`() {
        // 单一标签行
        assertNull(OcrScreenParser.splitEmbeddedOptionLabels("A.小于1秒"))
        assertNull(OcrScreenParser.splitEmbeddedOptionLabels("B. 定期检验的检验结论为“不符合要求"))
        // 无标签
        assertNull(OcrScreenParser.splitEmbeddedOptionLabels("1-2秒"))
        assertNull(OcrScreenParser.splitEmbeddedOptionLabels("装置缺失或失效"))
        // 字母紧邻（CD.光盘 / 误标 0A.）不视为选项标签
        assertNull(OcrScreenParser.splitEmbeddedOptionLabels("CD.光盘读取"))
        assertNull(OcrScreenParser.splitEmbeddedOptionLabels("0A. 小于1秒"))
        // 非相邻字母序（A→C）不拆（防正文里的引用如 "A.见C.说明"）
        assertNull(OcrScreenParser.splitEmbeddedOptionLabels("A.见C.说明"))
    }

    // ---------- q69 端到端：拆分后 4 选项分离、无 conflict ----------

    /** 真机 q69 探针原始行（含被并框的 "]C.快开…" 行） */
    private val q69Lines = listOf(
        line("多选题", 104, 622),
        line("69.压力容器有下列哪些情形之一仍继续使用", 522, 685),
        line("A. 固定式压力容器改做移动式压力容器使", 586, 825),
        line("B. 定期检验的检验结论为“不符合要求", 564, 1022),
        line("]C.快开门式压力容器的快开安全保护联锁", 589, 1122),
        line("装置缺失或失效", 300, 1220),
        line("D. 固定式压力容器、移动式压力容器的安", 599, 1320),
        line("全阀、爆破片装置、紧急切断装置缺失或失效", 500, 1420),
        line("上一题", 330, 1560),
        line("提交试卷", 546, 1560),
        line("下一题", 808, 1560)
    )

    private val q69Bank = listOf(
        Question(
            QuestionType.MULTIPLE,
            "压力容器有下列哪些情形之一仍继续使用的,应判定为重大事故隐患?",
            listOf(
                BankOption('A', "定期检验的检验结论为“不符合要求”"),
                BankOption('B', "固定式压力容器改做移动式压力容器使用"),
                BankOption('C', "固定式压力容器、移动式压力容器的安全阀、爆破片装置、紧急切断装置缺失或失效"),
                BankOption('D', "快开门式压力容器的快开安全保护联锁装置缺失或失效")
            ),
            "ABCD",
            listOf(
                "定期检验的检验结论为“不符合要求”",
                "固定式压力容器改做移动式压力容器使用",
                "固定式压力容器、移动式压力容器的安全阀、爆破片装置、紧急切断装置缺失或失效",
                "快开门式压力容器的快开安全保护联锁装置缺失或失效"
            )
        )
    )

    @Test
    fun `q69并框行拆分后产出4个独立选项`() {
        val snap = OcrScreenParser.parse(q69Lines)
        assertTrue("应解析出快照", snap != null)
        assertEquals("应为 4 个选项（C 不再被吞进 B）", 4, snap!!.options.size)
        val texts = snap.options.map { it.text }
        println("拆分后选项 = $texts")
        assertTrue("B 选项不应被 C 污染", texts[1].length < 20)
        assertTrue("应存在独立的 C 快开门式选项", texts[2].contains("快开"))
        assertTrue("应存在 D 安全阀选项", texts[3].contains("安全阀") || texts[3].contains("爆破片"))
    }

    @Test
    fun `q69端到端-匹配不再conflict产出点击`() {
        val snap = OcrScreenParser.parse(q69Lines)!!
        val d = MatchDecider(QuestionMatcher(q69Bank)).decide(snap)
        println("q69 决策 = $d")
        assertTrue("应产出点击决策（修复前为 conflict PAUSE），实际=$d", d is FlowDecision.Click)
        assertEquals("4 个选项全为答案", listOf(0, 1, 2, 3), (d as FlowDecision.Click).indices)
    }
}
