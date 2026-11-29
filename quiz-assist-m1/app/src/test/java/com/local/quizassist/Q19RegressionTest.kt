package com.local.quizassist

import com.local.quizassist.core.matcher.QuestionMatcher
import com.local.quizassist.core.model.QuestionType
import com.local.quizassist.engine.MatchDecider
import com.local.quizassist.engine.model.FlowDecision
import com.local.quizassist.engine.model.ScreenOption
import com.local.quizassist.engine.model.ScreenSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 真机回归（2026-11-29 16:57）：q19 PAUSE「屏幕未找到答案文字：2026.9.30」。
 *
 * 现场事实（日志 + 截图 OCR + 截图像素分析，三方取证）：
 * · 屏幕题干 =「19.涉及甲、乙类火灾危险性…（征求意见稿）中规定的重大生产安全事故隐患。」
 * · 屏幕 4 个选项 = 休息室 / 巡检室 / 外操室（含人员固定操作岗位）/ 办公室
 * · 选项标记 = 直边方框（x=92..140 恒定 36 行）→ **多选题**（复选框），非单选圆圈
 * · 真机 inferType 误判为 SINGLE（日志「类型=SINGLE」）→ preferType 过滤把正确题挡在候选池外
 * · 题库 id=158 = 同一道题（MULTIPLE，答案 ABCD = 4 个选项文字），与屏幕选项**完全一致**
 * · 题库 id=108 = 另一道题（SINGLE，答案「2026.9.30」），与屏幕毫无关系，
 *   但它的题干与 q19 题干共享长法规名「…重大生产安全事故隐患判定」，
 *   旧版「截断容错」通道用 lcs/min(len) 算覆盖率 → 0.871 误命中 → 答出 2026.9.30
 *   → 屏幕上找不到该文字 → PAUSE。
 *
 * 修复：截断容错通道改用**锚定 LCS**（公共部分必须落在 OCR 题干开头）→ id=108 被排除。
 */
class Q19RegressionTest {

    /** 真机 OCR 读到的屏幕题干（截图 OCR 全文，含「19.」题号前缀） */
    private val screenStem =
        "19.涉及甲、乙类火灾危险性、爆炸危险性、急性毒性（类别1、类别2）化学品或爆炸性粉尘的厂房" +
            "（含装置或车间）或仓库内设置（  ）等人员聚集场所，属于《化工和危险化学品生产经营企业重大生产安全" +
            "事故隐患判定标准》（征求意见稿）中规定的重大生产安全事故隐患。"

    /** 真机屏幕 4 个选项（截图 OCR 原文） */
    private val screenOptions = listOf("休息室", "巡检室", "外操室（含人员固定操作岗位）", "办公室")

    private fun snapshot(type: QuestionType = QuestionType.SINGLE) = ScreenSnapshot(
        stem = screenStem,
        type = type,
        options = screenOptions.mapIndexed { i, t ->
            ScreenOption(index = i, label = ('A' + i).toString(), text = t)
        },
        hasNextButton = true,
        isSubmitScreen = false,
        nextButtonCenter = null
    )

    @Test
    fun `真实题库下q19必须命中id158而不是id108`() {
        val bank = RealBank.load()
        assertTrue("题库未加载", bank.size > 100)

        val m = QuestionMatcher(bank).match(screenStem, QuestionType.SINGLE)
        assertNotNull("应命中题目", m)
        assertTrue(
            "必须命中 id=158（火灾危险性多选题），实际命中「${m!!.question.stem.take(24)}」",
            m.question.stem.startsWith("涉及甲、乙类火灾危险性")
        )
        // 答案文字必须是屏幕上的 4 个选项
        assertEquals(4, m.question.answerTexts.size)
        assertTrue(
            "答案文字应与屏幕选项一致",
            m.question.answerTexts.all { a -> screenOptions.any { o -> o.contains(a) || a.contains(o) } }
        )
    }

    @Test
    fun `真实题库下q19端到端应产出CLICK而非PAUSE`() {
        val bank = RealBank.load()
        val decider = MatchDecider(QuestionMatcher(bank))
        val d = decider.decide(snapshot(QuestionType.SINGLE))
        assertTrue("端到端应产出 CLICK，实际=$d", d is FlowDecision.Click)
        if (d is FlowDecision.Click) {
            assertEquals("应选中全部 4 个选项", 4, d.indices.size)
        }
    }

    @Test
    fun `共享法规长名的干扰题不得被误命中`() {
        // id=108「《…重大生产安全事故隐患判定准则》自（ ）实施」与 q19 题干共享长法规名，
        // 但它**不是** q19 —— 截断容错通道必须把它排除（锚定要求公共部分在题干开头）。
        val bank = RealBank.load()
        val q108 = bank.first { it.stem.contains("隐患判定准则") }
        val m = QuestionMatcher(bank).match(screenStem, QuestionType.SINGLE)
        assertNotNull(m)
        assertTrue(
            "绝不能命中 id=108（答案 2026.9.30）",
            m!!.question.answerTexts.none { it.contains("2026.9.30") }
        )
    }

    @Test
    fun `题库整体自查：任意题首行截断都不得误配到别的题`() {
        val bank = RealBank.load()
        val matcher = QuestionMatcher(bank)
        var wrong = 0
        var hit = 0
        val wrongCases = mutableListOf<String>()
        for (q in bank) {
            // 模拟屏幕只显示题干首行（真机实测常态）
            for (len in listOf(12, 16, 20, 26, 32)) {
                if (len >= q.stem.length) continue
                val r = matcher.match(q.stem.take(len))
                if (r == null || r.ambiguous) continue
                if (r.question.stem == q.stem) hit++ else {
                    wrong++
                    if (wrongCases.size < 5) {
                        wrongCases += "「${q.stem.take(len)}」→ 误配「${r.question.stem.take(22)}」"
                    }
                }
            }
        }
        wrongCases.forEach { println("  ! $it") }
        println("首行截断自查：命中=$hit 误配=$wrong")
        assertEquals("存在截断误配：$wrongCases", 0, wrong)
    }

    /**
     * 题型误判残留风险自查（真机 q19 的第二个诱因）：
     * 屏幕题型被误判时，preferType 会把候选池限制到某一题型。
     * 本测试在**决策器层**验证：题型误判 + 题干首行截断 的组合下，
     * 决策器必须靠「屏幕选项强过滤 + 候选救援」回到正确题目并给出正确点击，
     * 绝不产生**错误点击**。
     */
    @Test
    fun `题型误判加首行截断时端到端仍必须答对`() {
        val bank = RealBank.load()
        val decider = MatchDecider(QuestionMatcher(bank))
        var correct = 0
        var paused = 0
        var wrongClick = 0
        val wrongCases = mutableListOf<String>()

        for (q in bank) {
            if (q.options.isEmpty() || q.answerTexts.isEmpty()) continue
            // 故意用错误题型（与真题型相反）模拟 inferType 误判
            val wrongType = if (q.type == QuestionType.SINGLE) QuestionType.MULTIPLE else QuestionType.SINGLE
            val screenOptions = q.options.map { it.text }
            val stemCut = q.stem.take(24)
            if (stemCut.length < 8) continue

            val snap = ScreenSnapshot(
                stem = stemCut,
                type = wrongType,
                options = screenOptions.mapIndexed { i, t ->
                    ScreenOption(index = i, label = q.options[i].letter?.toString(), text = t)
                },
                hasNextButton = true,
                isSubmitScreen = false,
                nextButtonCenter = null
            )
            when (val d = decider.decide(snap)) {
                is FlowDecision.Click -> {
                    // 点击的选项集合必须等于题库答案文字在屏幕选项中的位置
                    val expected = q.answerTexts.mapNotNull { a ->
                        screenOptions.indexOfFirst { it == a }.takeIf { it >= 0 }
                    }
                    if (d.indices.sorted() == expected.sorted()) correct++
                    else {
                        wrongClick++
                        if (wrongCases.size < 8) {
                            wrongCases += "「${q.stem.take(24)}」(${wrongType}) → 点 ${d.indices}，应为 $expected"
                        }
                    }
                }
                is FlowDecision.Pause -> paused++
                else -> {}
            }
        }
        wrongCases.forEach { println("  ! $it") }
        println("题型误判+截断 端到端：正确=$correct 暂停=$paused 错误点击=$wrongClick")
        assertEquals("出现错误点击：$wrongCases", 0, wrongClick)
    }
}
