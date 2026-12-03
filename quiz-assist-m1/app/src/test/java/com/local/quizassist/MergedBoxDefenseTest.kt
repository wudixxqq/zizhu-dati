package com.local.quizassist

import com.local.quizassist.core.matcher.QuestionMatcher
import com.local.quizassist.core.model.BankOption
import com.local.quizassist.core.model.Question
import com.local.quizassist.core.model.QuestionType
import com.local.quizassist.engine.DefenseCounters
import com.local.quizassist.engine.FlowPolicy
import com.local.quizassist.engine.MatchDecider
import com.local.quizassist.engine.model.FlowDecision
import com.local.quizassist.engine.model.Point
import com.local.quizassist.engine.model.ScreenOption
import com.local.quizassist.engine.model.ScreenSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 并框防御 + ROI 单选项触发（真机 q41，2026-11-29 12:39）。
 *
 * 异常链路：OCR 把 B「二」/C「一、二」两行并成一个检测框「二一、二」→
 * 答案「一、二」经包含通道命中并框（0.96）→ 点击落在并框中心，实际命中 B 行 →
 * 系统「选了 B」而题库标准答案是 C。
 *
 * 修复：① MatchDecider 并框防御——非精确命中的选项文字含**题库其他选项**文字 →
 * 保守 PAUSE 并给出正确答案；② ROI 触发面扩至「仅 1 个选项」，放大档通常能拆回 3 行。
 */
class MergedBoxDefenseTest {

    private val q41 = Question(
        QuestionType.SINGLE,
        "构成（ ）级重大危险源危险化学品罐区各储罐进、出液相物料的切断功能缺失或失效，属于重大事故隐患",
        listOf(BankOption('A', "一"), BankOption('B', "二"), BankOption('C', "一、二")),
        "C", listOf("一、二")
    )

    private fun snap(optionTexts: List<String>, stem: String =
        "41.构成（）级重大危险源危险化学品罐区各储罐进、出液相物料的切断") = ScreenSnapshot(
        stem = stem,
        type = QuestionType.SINGLE,
        options = optionTexts.mapIndexed { i, t ->
            ScreenOption(i, t, ('A' + i).toString(), center = Point(213, 941 + 100 * i))
        },
        hasNextButton = true,
        isSubmitScreen = false
    )

    @Test
    fun `真机并框场景-必须PAUSE不得错点`() {
        val d = MatchDecider(QuestionMatcher(listOf(q41)))
            .decide(snap(listOf("二一、二")))
        assertTrue("并框应暂停（修复前 Click idx0 错点 B 行），实际=$d", d is FlowDecision.Pause)
        assertTrue((d as FlowDecision.Pause).reason.contains("并框"))
    }

    @Test
    fun `正常三选项-精确命中C照常点击`() {
        val d = MatchDecider(QuestionMatcher(listOf(q41)))
            .decide(snap(listOf("一", "二", "一、二")))
        assertTrue("应正常点击，实际=$d", d is FlowDecision.Click)
        assertEquals("答案一、二 → idx2（C）", listOf(2), (d as FlowDecision.Click).indices)
    }

    @Test
    fun `合法包含命中不误伤-选项含答案加长尾且无其他选项文字`() {
        // 屏幕选项带 OCR 噪声尾巴（含答案+无关字符），但不含其他题库选项 → 正常点击
        val q = Question(
            QuestionType.SINGLE, "创伤包扎范围为超出伤口（）",
            listOf(BankOption('A', "1-2cm"), BankOption('B', "5-10cm"), BankOption('C', "10-15cm")),
            "B", listOf("5-10cm")
        )
        val d = MatchDecider(QuestionMatcher(listOf(q)))
            .decide(snap(listOf("1-2cm", "5-10cm伤口边缘", "10-15cm"), stem = "创伤包扎范围为超出伤口（）"))
        assertTrue("合法包含应点击，实际=$d", d is FlowDecision.Click)
        assertEquals(listOf(1), (d as FlowDecision.Click).indices)
    }

    @Test
    fun `ROI触发面-空单短选项`() {        assertTrue(FlowPolicy.needsRoiRecovery(emptyList()))
        assertTrue("单选项（并框坏帧）必须触发", FlowPolicy.needsRoiRecovery(listOf("二一、二")))
        assertTrue(FlowPolicy.needsRoiRecovery(listOf("长文本选项内容", "5")))
        assertFalse(FlowPolicy.needsRoiRecovery(listOf("半卧位", "复原体位", "仰卧位", "俯卧位")))
    }

    @Test
    fun `ROI触发面-行中内嵌标签并框-真机q63`() {
        // 真机 2026-12-02 18:37 q63：B/C 两行被 det 并框成「清除口腔内异物开放气道C。心脏按压」，
        // 两行均长文本（①②③不命中）→ 旧触发面漏掉，并框原样保留只能 PAUSE 报人工。
        // 新条件④：汉字后紧跟 B~F 标签+分隔符 = 并框特征 → 触发 ROI/投影拆行。
        assertTrue("内嵌 C。标签必须触发",
            FlowPolicy.needsRoiRecovery(listOf("口对口人工呼吸", "清除口腔内异物开放气道C。心脏按压")))
        // 正常行首标签不算并框（标签前没有汉字）
        assertFalse(FlowPolicy.needsRoiRecovery(listOf("A. 口对口人工呼吸", "B. 清除口腔内异物开放气道", "C. 心脏按压")))
        // 合法正文含字母但不带分隔符不误触
        assertFalse(FlowPolicy.needsRoiRecovery(listOf("AB型血患者", "O型血患者")))
    }

    @Test
    fun `ROI触发面-标签缺号漏行-真机q93`() {
        // 真机 2026-12-02 18:49 q93：屏幕 5 选项（A.风险评价…E.风险分级），主档漏读 A 行，
        // 标签=[B,C,D,E] 全部长文本 → 旧触发面①~④全不命中，答案「风险评价」被模糊兜底
        // 硬塞给「风险分级」→ 冲突 PAUSE。新条件⑤：标签缺 A = 漏行铁证 → 触发救援。
        val texts = listOf("典型措施制定", "风险点识别", "危险源辨识", "风险分级")
        assertTrue("缺 A 必须触发", FlowPolicy.needsRoiRecovery(texts, listOf("B", "C", "D", "E")))
        assertTrue("中间断号（缺 B）必须触发", FlowPolicy.needsRoiRecovery(texts, listOf("A", "C", "D", "E")))
        // 连续 A 起序列不触发
        assertFalse(FlowPolicy.needsRoiRecovery(texts, listOf("A", "B", "C", "D")))
        // 无标签（字母全丢失/判断题式布局）不参与缺号判定（文本取长避开条件②短选项规则）
        assertFalse(FlowPolicy.needsRoiRecovery(listOf("口对口人工呼吸法", "胸外心脏按压法"), listOf(null, null)))
        // 字母丢失（null）不参与缺号判定：[A,null,C] 排序 [A,C] vs 期望 [A,B] → 触发（B 行标签与正文同失，可疑）
        assertTrue(FlowPolicy.needsRoiRecovery(texts, listOf("A", null, "C")))
    }

    @Test
    fun `真机1255场景-C行整行误读时不得包含窃取错点`() {
        // rec 把 C「一、二」读成「—」（正文归一化后为空），B「一」也误读；
        // 答案「一、二」经包含命中 A「二」0.95 → 修复前 Click idx0 又错点「二」。
        // 修复后：A 行恰等于题库其他选项原文 → 包含窃取防御 → PAUSE 给出正确答案。
        val d = MatchDecider(QuestionMatcher(listOf(q41)))
            .decide(snap(listOf("二", "—", "—")))
        assertTrue("窃取应暂停（修复前错点二），实际=$d", d is FlowDecision.Pause)
    }

    @Test
    fun `真机q22-答案行横杠误读不得误判窃取`() {
        // 真机 2026-12-02 18:25 q22：答案行「一、二」被 OCR 读成「—、二」，
        // 归一化剥标点后与题库选项「二」相同 → 旧包含窃取判定把**已读出的答案行自己**
        // 当成被窃取目标，屏幕明明有正确答案却 PAUSE。
        // 修复后按原文比较：「—、二」≠「二」→ 正常点击答案行 idx1。
        val d = MatchDecider(QuestionMatcher(listOf(q41)))
            .decide(snap(listOf("—", "—、二", "二", "-")))
        assertTrue("应点击答案行而非暂停，实际=$d", d is FlowDecision.Click)
        assertEquals("答案「一、二」→ 误读行 idx1", listOf(1), (d as FlowDecision.Click).indices)
    }

    @Test
    fun `q28数字等价场景不被窃取防御误伤`() {
        // C 误读「1」≠ 任何题库选项原文 → 数字等价命中通道保持可用
        val d = MatchDecider(QuestionMatcher(listOf(q41)))
            .decide(snap(listOf("二", "一", "1")))
        assertTrue("数字等价命中应正常（或至少不因窃取防御暂停），实际=$d",
            d !is FlowDecision.Pause || !d.reason.contains("其他选项完全相同"))
    }

    @Test
    fun `DefenseCounters-防御与冲突通道计数`() {
        // 升级计划 P2：埋点必须与既有暂停路径同触发点（只计数、不改判定）
        DefenseCounters.reset()
        try {
            // 并框防御
            MatchDecider(QuestionMatcher(listOf(q41))).decide(snap(listOf("二一、二")))
            assertEquals(1, DefenseCounters.mergedBoxPause.get())
            // 包含窃取防御
            MatchDecider(QuestionMatcher(listOf(q41))).decide(snap(listOf("二", "—", "—")))
            assertEquals(1, DefenseCounters.stolenPause.get())
            // 冲突暂停：屏幕仅「风险分级」行，答案「风险评价」经模糊兜底撞同一行，
            // 一对一分配无法消解 → conflictPause 计数（真机 q93 同型）
            val q93 = Question(
                QuestionType.MULTIPLE, "企业风险分级管控组织实施哪些工作",
                listOf(BankOption('A', "风险分级"), BankOption('B', "风险评价")),
                "AB", listOf("风险分级", "风险评价")
            )
            val d = MatchDecider(QuestionMatcher(listOf(q93)))
                .decide(snap(listOf("风险分级"), stem = "企业风险分级管控组织实施哪些工作"))
            assertTrue("应冲突暂停，实际=$d",
                d is FlowDecision.Pause && d.reason.startsWith("答案文字命中多个屏幕选项"))
            assertEquals(1, DefenseCounters.conflictPause.get())
            // 报告口径：snapshot 键值与计数一致
            val map = DefenseCounters.snapshot().toMap()
            assertEquals(1, map["并框防御触发"])
            assertEquals(1, map["包含窃取防御触发"])
            assertEquals(1, map["冲突暂停(重采后仍冲突)"])
        } finally {
            DefenseCounters.reset()
        }
    }
}
