package com.local.quizassist

import com.local.quizassist.core.matcher.QuestionMatcher
import com.local.quizassist.core.model.BankOption
import com.local.quizassist.core.model.Question
import com.local.quizassist.core.model.QuestionType
import com.local.quizassist.engine.MatchDecider
import com.local.quizassist.engine.OcrScreenParser
import com.local.quizassist.engine.OcrTextCleaner
import com.local.quizassist.engine.model.FlowDecision
import com.local.quizassist.engine.model.Point
import com.local.quizassist.engine.model.ScreenSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 集合补全推断回归（第 68 题真机场景）。
 *
 * 原始 OCR：
 *   □A.设备@200,1114 / **B.@179,1210**（正文「技术」整段没识别出来）/ □C.生产 / □D.安全
 * 题库答案 4 项：技术、生产、设备、安全 → 文字匹配只能命中 3 项，报「未找到答案文字：技术」。
 *
 * 推断依据（数学上唯一）：答案数 = 选项数 = 4，已匹配 3，仅 1 个答案未匹配，
 * 仅 1 个选项正文为空 → 剩余答案只能落在该选项。
 */
class SetCompletionInferenceTest {

    private val question = Question(
        QuestionType.MULTIPLE,
        "涉及“两重点一重大”生产装置储存设施的企业(加油站除外)主要负责人,主管()的负责人," +
            "专职安全生产管理人员不具备化学、化工、安全等相关专业大专及以上学历",
        listOf(
            BankOption('A', "设备"), BankOption('B', "技术"),
            BankOption('C', "生产"), BankOption('D', "安全")
        ),
        "ABCD", listOf("设备", "技术", "生产", "安全")
    )
    private val decider = MatchDecider(QuestionMatcher(listOf(question)))

    private fun line(text: String, x: Int, y: Int) =
        OcrScreenParser.OcrLine(OcrTextCleaner.stripLeadingDecoration(text), Point(x, y))

    @Test
    fun `字母行正文缺失时保留空槽位`() {
        val snap = OcrScreenParser.parse(
            listOf(
                line("68.涉及“两重点一重大”生产装置储存设施的企业", 526, 684),
                line("□A.设备", 200, 1114),
                line("B.", 179, 1210),          // ← 正文「技术」丢失
                line("□C.生产", 202, 1311),
                line("□D.安全", 202, 1409),
                line("下一题", 801, 1500)
            )
        )!!
        assertEquals("应保留 4 个槽位（含 1 个空正文）", 4, snap.options.size)
        assertEquals("设备", snap.options[0].text)
        assertEquals("空正文槽位应带字母 B", "B", snap.options[1].label)
        assertTrue("空正文槽位仍需坐标以便点击", snap.options[1].center != null)
    }

    @Test
    fun `集合补全可唯一推断出缺失答案`() {
        val snap = OcrScreenParser.parse(
            listOf(
                line("68.涉及“两重点一重大”生产装置储存设施的企业", 526, 684),
                line("□A.设备", 200, 1114),
                line("B.", 179, 1210),
                line("□C.生产", 202, 1311),
                line("□D.安全", 202, 1409),
                line("下一题", 801, 1500)
            )
        )!!
        val d = decider.decide(snap)
        assertTrue("应给出点击决策，实际=$d", d is FlowDecision.Click)
        assertEquals(listOf(0, 1, 2, 3), (d as FlowDecision.Click).indices)
    }

    @Test
    fun `数量对不上时不做推断`() {
        // 答案 3 项（含「科技」，屏幕上没有），选项 4 个（含空槽）→ 数量不一致 → 不推断 → 暂停
        val q3 = Question(
            QuestionType.MULTIPLE, "题干",
            listOf(BankOption('A', "设备"), BankOption('B', "科技"), BankOption('C', "安全")),
            "ABC", listOf("设备", "科技", "安全")
        )
        val snap = ScreenSnapshot(
            stem = "题干",
            type = QuestionType.MULTIPLE,
            options = listOf(
                com.local.quizassist.engine.model.ScreenOption(0, "设备"),
                com.local.quizassist.engine.model.ScreenOption(1, "", "B"),
                com.local.quizassist.engine.model.ScreenOption(2, "生产"),
                com.local.quizassist.engine.model.ScreenOption(3, "安全")
            ),
            hasNextButton = true,
            isSubmitScreen = false
        )
        val d = MatchDecider(QuestionMatcher(listOf(q3))).decide(snap)
        assertTrue("数量不一致时不得推断，实际=$d", d is FlowDecision.Pause)
    }

    @Test
    fun `多个空槽位时不做推断`() {
        val snap = ScreenSnapshot(
            stem = question.stem,
            type = QuestionType.MULTIPLE,
            options = listOf(
                com.local.quizassist.engine.model.ScreenOption(0, "设备"),
                com.local.quizassist.engine.model.ScreenOption(1, "", "B"),
                com.local.quizassist.engine.model.ScreenOption(2, "", "C"),
                com.local.quizassist.engine.model.ScreenOption(3, "安全")
            ),
            hasNextButton = true,
            isSubmitScreen = false
        )
        val d = decider.decide(snap)
        assertTrue("两个空槽位无法唯一推断，实际=$d", d is FlowDecision.Pause)
    }
}
