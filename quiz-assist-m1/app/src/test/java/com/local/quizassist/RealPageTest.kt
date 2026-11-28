package com.local.quizassist

import com.local.quizassist.core.matcher.QuestionMatcher
import com.local.quizassist.core.model.BankOption
import com.local.quizassist.core.model.Question
import com.local.quizassist.core.model.QuestionType
import com.local.quizassist.engine.MatchDecider
import com.local.quizassist.engine.NodeScreenParser
import com.local.quizassist.engine.model.FlowDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 真实页面适配测试。
 * 数据全部取自微信小程序「在线练习」页实际截图（Screenshot_2026-11-26-21-03-27）。
 * 页面文本包含：标题、统计卡、计时器、题型标签、题干、选项、底部三个按钮。
 */
class RealPageTest {

    /** 截图页面的完整节点文本（按屏幕阅读顺序） */
    private val realPageNodes = listOf(
        "在线练习",
        "166:38:55",
        "总题目", "195",
        "已完成", "0",
        "未完成", "195",
        "单选题",
        "1.在心肺复苏急救中推荐的每次吹气时间为[ ]。( )",
        "A. 小于1秒",
        "B. 1-2秒",
        "C. 超过2秒",
        "上一题",
        "提交试卷",
        "下一题"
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
    fun `真实页面解析出正确题干与选项`() {
        val snap = NodeScreenParser.parse(realPageNodes)
        assertNotNull("真实页面应能解析出快照", snap)
        assertEquals("1.在心肺复苏急救中推荐的每次吹气时间为[ ]。( )", snap!!.stem)
        assertEquals(3, snap.options.size)
        assertEquals(listOf("小于1秒", "1-2秒", "超过2秒"), snap.options.map { it.text })
        assertEquals(listOf("A", "B", "C"), snap.options.map { it.label })
        assertEquals(QuestionType.SINGLE, snap.type)
        assertTrue(snap.hasNextButton)
    }

    @Test
    fun `常驻的提交试卷按钮不被误判为提交页`() {
        val snap = NodeScreenParser.parse(realPageNodes)!!
        // 「提交试卷」每页常驻，不能触发提交停止
        assertFalse("常驻「提交试卷」按钮不应被判定为提交页", snap.isSubmitScreen)
    }

    @Test
    fun `真实页面端到端决策命中B选项`() {
        val snap = NodeScreenParser.parse(realPageNodes)!!
        val d = decider.decide(snap)
        assertTrue("应产出点击决策，实际=$d", d is FlowDecision.Click)
        assertEquals(listOf(1), (d as FlowDecision.Click).indices)
    }

    @Test
    fun `统计卡与计时器不污染题干`() {
        val snap = NodeScreenParser.parse(realPageNodes)!!
        assertFalse("题干不应是统计数字", snap.stem.all { it.isDigit() })
        assertFalse("题干不应包含「总题目」", snap.stem.contains("总题目"))
        assertFalse("题干不应包含计时器", snap.stem.contains("166"))
    }

    @Test
    fun `选项字母与文字被拆成两个节点时仍能合并`() {
        // 部分 WebView 把「A.」和「小于1秒」渲染为独立节点
        val splitNodes = listOf(
            "在线练习",
            "单选题",
            "1.在心肺复苏急救中推荐的每次吹气时间为[ ]。( )",
            "A.", "小于1秒",
            "B.", "1-2秒",
            "C.", "超过2秒",
            "下一题"
        )
        val snap = NodeScreenParser.parse(splitNodes)!!
        assertEquals(3, snap.options.size)
        assertEquals(listOf("小于1秒", "1-2秒", "超过2秒"), snap.options.map { it.text })
        assertEquals(listOf("A", "B", "C"), snap.options.map { it.label })
        val d = decider.decide(snap)
        assertTrue(d is FlowDecision.Click)
        assertEquals(listOf(1), (d as FlowDecision.Click).indices)
    }

    @Test
    fun `真正出现确认提交文案时判定为提交页`() {
        val confirmNodes = realPageNodes + "确认提交"
        val snap = NodeScreenParser.parse(confirmNodes)!!
        assertTrue("确认态文案应判定为提交页", snap.isSubmitScreen)
        assertTrue(decider.decide(snap) is FlowDecision.StopAtSubmit)
    }

    @Test
    fun `判断题页面解析`() {
        val judgeNodes = listOf(
            "在线练习",
            "判断题",
            "1.骨折伤员固定伤处力求稳妥牢固，要固定骨折的两端和上下两个关节。",
            "A. 对",
            "B. 错",
            "上一题", "提交试卷", "下一题"
        )
        val snap = NodeScreenParser.parse(judgeNodes)!!
        assertEquals(QuestionType.JUDGE, snap.type)
        assertEquals(listOf("对", "错"), snap.options.map { it.text })
    }

    @Test
    fun `判断题按钮无字母前缀时也能解析`() {
        val judgeNodes = listOf(
            "判断题",
            "1.烧伤发生后，应立即给伤员口服大量淡盐水。",
            "正确",
            "错误",
            "下一题"
        )
        val snap = NodeScreenParser.parse(judgeNodes)!!
        assertEquals(QuestionType.JUDGE, snap.type)
        assertEquals(listOf("正确", "错误"), snap.options.map { it.text })
    }
}
