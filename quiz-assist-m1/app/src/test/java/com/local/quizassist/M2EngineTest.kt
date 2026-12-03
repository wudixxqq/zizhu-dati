package com.local.quizassist

import com.local.quizassist.core.model.BankOption
import com.local.quizassist.core.model.Question
import com.local.quizassist.core.model.QuestionType
import com.local.quizassist.core.matcher.QuestionMatcher
import com.local.quizassist.engine.FlowPolicy
import com.local.quizassist.engine.MatchDecider
import com.local.quizassist.engine.NodeScreenParser
import com.local.quizassist.engine.model.FlowDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** M2 纯逻辑层测试：节点解析 + 匹配决策 + 流程策略，全部 JVM 可跑。 */
class M2EngineTest {

    private val bank = listOf(
        Question(
            QuestionType.SINGLE,
            "在心肺复苏急救中推荐的每次吹气时间为[  ]。",
            listOf(BankOption('A', "小于1秒"), BankOption('B', "1-2秒"), BankOption('C', "超过2秒")),
            "B", listOf("1-2秒")
        ),
        Question(
            QuestionType.MULTIPLE,
            "在处理烧伤患者时，以下哪些措施恰当的有(   )",
            listOf(
                BankOption('A', "立即涂抹药膏"), BankOption('B', "消除烧伤原因"),
                BankOption('C', "用酒精消毒"), BankOption('D', "用无菌纱布包扎伤口")
            ),
            "BD", listOf("消除烧伤原因", "用无菌纱布包扎伤口")
        ),
        Question(
            QuestionType.JUDGE,
            "心肺复苏时胸外按压深度越大越好。",
            listOf(BankOption(null, "对"), BankOption(null, "错")),
            "错", listOf("错")
        )
    )
    private val decider = MatchDecider(QuestionMatcher(bank))

    @Test
    fun `节点文本解析出题干与选项`() {
        val snap = NodeScreenParser.parse(
            listOf(
                "1. 在心肺复苏急救中推荐的每次吹气时间为[  ]。",
                "A. 小于1秒", "B. 1-2秒", "C. 超过2秒",
                "上一题", "下一题", "提交试卷"
            )
        )!!
        assertEquals("1. 在心肺复苏急救中推荐的每次吹气时间为[  ]。", snap.stem)
        assertEquals(3, snap.options.size)
        assertEquals("1-2秒", snap.options[1].text)
        assertEquals("B", snap.options[1].label)
        assertTrue(snap.hasNextButton)
        // 「提交试卷」按钮每页常驻，不等于进入提交页（见 RealPageTest）
        assertFalse(snap.isSubmitScreen)
    }

    @Test
    fun `小程序装饰文案不会被解析成题目`() {
        // Android 17 新机实测：WebView 未暴露题目文本，仅采到胶囊菜单节点 [更多, 关闭]，
        // 旧逻辑把「更多」当题干（选项=0）返回，导致 OCR 兜底永不触发、主循环空转。
        assertNull(NodeScreenParser.parse(listOf("更多", "关闭")))
    }

    @Test
    fun `单选题乱序选项点击决策`() {
        // 屏幕把题库 B 选项放在第 3 位（乱序）
        val snap = NodeScreenParser.parse(
            listOf(
                "在心肺复苏急救中推荐的每次吹气时间为[  ]。",
                "A. 超过2秒", "B. 小于1秒", "C. 1-2秒"
            )
        )!!
        val d = decider.decide(snap)
        assertTrue(d is FlowDecision.Click)
        assertEquals(listOf(2), (d as FlowDecision.Click).indices)
    }

    @Test
    fun `多选题乱序点击决策`() {
        val snap = NodeScreenParser.parse(
            listOf(
                "在处理烧伤患者时，以下哪些措施恰当的有(   )",
                "A. 立即涂抹药膏", "B. 用无菌纱布包扎伤口",
                "C. 消除烧伤原因", "D. 用酒精消毒"
            )
        )!!
        val d = decider.decide(snap)
        assertTrue(d is FlowDecision.Click)
        assertEquals(listOf(1, 2), (d as FlowDecision.Click).indices)
    }

    @Test
    fun `判断题同义词点击决策`() {
        val snap = NodeScreenParser.parse(
            listOf("心肺复苏时胸外按压深度越大越好。", "正确", "错误")
        )!!
        assertEquals(QuestionType.JUDGE, snap.type)
        val d = decider.decide(snap)
        assertTrue(d is FlowDecision.Click)
        // 题库答案「错」→ 屏幕「错误」在下标 1
        assertEquals(listOf(1), (d as FlowDecision.Click).indices)
    }

    @Test
    fun `未收录题返回Skip`() {
        val snap = NodeScreenParser.parse(
            listOf("这是一道题库里完全没有的新题目内容吗？", "A. 选项甲", "B. 选项乙")
        )!!
        assertTrue(decider.decide(snap) is FlowDecision.Skip)
    }

    @Test
    fun `常驻提交按钮不算提交页但确认弹窗算`() {
        // 真实页面每题都有「提交试卷」按钮，不能据此停止
        val normal = NodeScreenParser.parse(
            listOf("在心肺复苏急救中推荐的每次吹气时间为[  ]。", "A. 小于1秒", "B. 1-2秒", "提交试卷")
        )!!
        assertFalse(normal.isSubmitScreen)
        assertTrue(decider.decide(normal) is FlowDecision.Click)

        // 真正进入提交确认态才停止
        val confirm = NodeScreenParser.parse(
            listOf("在心肺复苏急救中推荐的每次吹气时间为[  ]。", "A. 小于1秒", "B. 1-2秒", "确认提交")
        )!!
        assertTrue(confirm.isSubmitScreen)
        assertTrue(decider.decide(confirm) is FlowDecision.StopAtSubmit)
    }

    @Test
    fun `渲染自愈重采白名单-冲突类纳入且其余零改动`() {
        // 既有两类：行为保持（兼容性验证）
        assertTrue(FlowPolicy.isTransientRenderPause("屏幕未找到答案文字：30：2"))
        assertTrue(FlowPolicy.isTransientRenderPause("题干命中 3 道相似题目，无法唯一确定"))
        // 新增冲突类（真机 2026-12-02 q93：漏渲染行致模糊兜底撞车）
        assertTrue(FlowPolicy.isTransientRenderPause("答案文字命中多个屏幕选项（歧义）"))
        // 白名单外的 Pause 一律不重采：并框/窃取是帧内容问题，重采无益且拖慢暂停
        assertFalse(FlowPolicy.isTransientRenderPause("疑似OCR并框：命中选项含其他选项文字（点击可能落错行），请人工点选正确选项"))
        assertFalse(FlowPolicy.isTransientRenderPause("疑似误读错位：目标选项与题库其他选项完全相同（答案行可能未被读出），请人工点选正确选项"))
        // 类别标签（日志追溯）
        org.junit.Assert.assertEquals("冲突类", FlowPolicy.transientPauseKind("答案文字命中多个屏幕选项（歧义）"))
        org.junit.Assert.assertEquals("缺字类", FlowPolicy.transientPauseKind("屏幕未找到答案文字：风险评价"))
        org.junit.Assert.assertEquals("缺字类", FlowPolicy.transientPauseKind("题干命中 3 道相似题目"))
    }

    @Test
    fun `翻页判定与失败计数策略`() {
        assertTrue(FlowPolicy.pageTurned("第1题题干", "第2题题干"))
        assertFalse(FlowPolicy.pageTurned("同一道题", "同一道题"))
        val counter = FlowPolicy.FailCounter(limit = 3)
        counter.recordFail(); counter.recordFail()
        assertFalse(counter.shouldPause())
        counter.recordFail()
        assertTrue(counter.shouldPause())
        counter.recordSuccess()
        assertFalse(counter.shouldPause())
    }
}
