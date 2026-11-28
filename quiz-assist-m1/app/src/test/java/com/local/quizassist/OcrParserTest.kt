package com.local.quizassist

import com.local.quizassist.core.matcher.QuestionMatcher
import com.local.quizassist.core.model.BankOption
import com.local.quizassist.core.model.Question
import com.local.quizassist.core.model.QuestionType
import com.local.quizassist.engine.MatchDecider
import com.local.quizassist.engine.OcrScreenParser
import com.local.quizassist.engine.model.FlowDecision
import com.local.quizassist.engine.model.Point
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M3 OCR 路径测试。
 * 数据按真实截图的 OCR 块特征构造：ML Kit 往往把「A.」与「小于1秒」拆成两个文本块，
 * 且会把同一行按视觉块切分，因此这里用「元素级」输入模拟。
 */
class OcrParserTest {

    private fun line(text: String, x: Int = 100, y: Int = 200) =
        OcrScreenParser.OcrLine(text, Point(x, y))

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
    fun `OCR整行文本解析出题目与选项`() {
        val snap = OcrScreenParser.parse(
            listOf(
                line("在线练习", 200, 100),
                line("总题目", 80, 180), line("195", 80, 220),
                line("已完成", 220, 180), line("0", 220, 220),
                line("未完成", 360, 180), line("195", 360, 220),
                line("单选题", 60, 320),
                line("1.在心肺复苏急救中推荐的每次吹气时间为[ ]。( )", 60, 380),
                line("A. 小于1秒", 80, 450),
                line("B. 1-2秒", 80, 520),
                line("C. 超过2秒", 80, 590),
                line("上一题", 120, 700), line("提交试卷", 250, 700), line("下一题", 380, 700)
            )
        )
        assertNotNull("OCR 应能解析出快照", snap)
        assertEquals("1.在心肺复苏急救中推荐的每次吹气时间为[ ]。( )", snap!!.stem)
        assertEquals(3, snap.options.size)
        assertEquals(listOf("小于1秒", "1-2秒", "超过2秒"), snap.options.map { it.text })
        assertEquals(QuestionType.SINGLE, snap.type)
        assertTrue(snap.hasNextButton)
        assertFalse("常驻提交按钮不应判为提交页", snap.isSubmitScreen)
    }

    @Test
    fun `OCR拆块时字母与文字能合并并保留坐标`() {
        val snap = OcrScreenParser.parse(
            listOf(
                line("单选题", 60, 320),
                line("1.在心肺复苏急救中推荐的每次吹气时间为[ ]。( )", 60, 380),
                line("A.", 80, 450), line("小于1秒", 110, 450),
                line("B.", 80, 520), line("1-2秒", 110, 520),
                line("C.", 80, 590), line("超过2秒", 110, 590),
                line("下一题", 380, 700)
            )
        )!!
        assertEquals(3, snap.options.size)
        assertEquals(listOf("A", "B", "C"), snap.options.map { it.label })
        // 坐标应来自文字块（不是字母块）
        assertEquals(110, snap.options[0].center!!.x)
        val d = decider.decide(snap)
        assertTrue(d is FlowDecision.Click)
        assertEquals(listOf(1), (d as FlowDecision.Click).indices)
    }

    @Test
    fun `OCR识别出确认提交文案时判为提交页`() {
        val snap = OcrScreenParser.parse(
            listOf(
                line("1.在心肺复苏急救中推荐的每次吹气时间为[ ]。( )", 60, 380),
                line("A. 小于1秒", 80, 450),
                line("确认提交", 250, 700)
            )
        )!!
        assertTrue(snap.isSubmitScreen)
        assertTrue(decider.decide(snap) is FlowDecision.StopAtSubmit)
    }

    @Test
    fun `OCR多选题乱序仍能命中`() {
        val multiBank = listOf(
            Question(
                QuestionType.MULTIPLE,
                "在处理烧伤患者时，以下哪些措施恰当的有(   )",
                listOf(
                    BankOption('A', "立即涂抹药膏"), BankOption('B', "消除烧伤原因"),
                    BankOption('C', "用酒精消毒"), BankOption('D', "用无菌纱布包扎伤口")
                ),
                "BD", listOf("消除烧伤原因", "用无菌纱布包扎伤口")
            )
        )
        val multiDecider = MatchDecider(QuestionMatcher(multiBank))
        val snap = OcrScreenParser.parse(
            listOf(
                line("多选题", 60, 320),
                line("在处理烧伤患者时，以下哪些措施恰当的有(   )", 60, 380),
                line("A. 立即涂抹药膏", 80, 450),
                line("B. 用无菌纱布包扎伤口", 80, 520),
                line("C. 消除烧伤原因", 80, 590),
                line("D. 用酒精消毒", 80, 660),
                line("下一题", 380, 760)
            )
        )!!
        val d = multiDecider.decide(snap)
        assertTrue(d is FlowDecision.Click)
        assertEquals(listOf(1, 2), (d as FlowDecision.Click).indices)
    }

    @Test
    fun `OCR判断题按钮识别`() {
        val snap = OcrScreenParser.parse(
            listOf(
                line("判断题", 60, 320),
                line("1.烧伤发生后，应立即给伤员口服大量淡盐水。", 60, 380),
                line("正确", 100, 450),
                line("错误", 100, 520),
                line("下一题", 380, 640)
            )
        )!!
        assertEquals(QuestionType.JUDGE, snap.type)
        assertEquals(listOf("正确", "错误"), snap.options.map { it.text })
    }
}
