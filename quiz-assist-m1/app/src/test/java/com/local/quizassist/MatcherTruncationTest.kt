package com.local.quizassist

import com.local.quizassist.core.TextNormalizer
import com.local.quizassist.core.matcher.QuestionMatcher
import com.local.quizassist.core.model.BankOption
import com.local.quizassist.core.model.Question
import com.local.quizassist.core.model.QuestionType
import com.local.quizassist.data.import.QuestionBankParser
import com.local.quizassist.data.xlsx.MiniXlsxReader
import com.local.quizassist.engine.FlowPolicy
import com.local.quizassist.engine.MatchDecider
import com.local.quizassist.engine.model.FlowDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 题干截断容错测试。
 *
 * 背景（2026-11-27 真机日志）：小程序题干折成两行，快照只取到首行，例如
 *   "2.判断意识、呼吸、脉搏,以确定患者心跳呼"
 * 与题库完整题干的 LCS 相似度只有 ~0.57 < 0.85 → 被判「未收录」→ 不作答。
 */
class MatcherTruncationTest {

    private fun q(stem: String, vararg opts: String, ans: String) = Question(
        QuestionType.SINGLE, stem,
        opts.mapIndexed { i, t -> BankOption('A' + i, t) },
        ans, opts.filterIndexed { i, _ -> ans.contains('A' + i) }
    )

    private val bank = listOf(
        q("判断意识、呼吸、脉搏,以确定患者心跳呼吸停止,应在多长时间内完成", "10分钟", "10秒", "15秒", "20秒", ans = "B"),
        q("使用各类特种设备（不含气瓶）总量（  ）台以上（含20台）的使用单位应设置机构", "20", "30", "40", ans = "A"),
        q("使用各类特种设备（不含气瓶）总量（  ）台以上（含50台）的使用单位应设置机构", "40", "50", "60", ans = "B"),
        q("《化工和危险化学品生产经营企业重大生产安全事故隐患判定标准》自（ ）实施", "2026.10.30", "2026.8.30", "2026.9.30", ans = "C")
    )
    private val matcher = QuestionMatcher(bank)

    @Test
    fun `题干只有首行时仍能唯一命中`() {
        val r = matcher.match("2.判断意识、呼吸、脉搏,以确定患者心跳呼")!!
        assertTrue("应通过截断容错命中", r.truncated)
        assertEquals(bank[0].stem, r.question.stem)
        assertEquals(false, r.ambiguous)
    }

    @Test
    fun `首行含OCR错字也能命中`() {
        // 真机实测 OCR 多识出「便」和「设」
        val r = matcher.match("7.使便用各类特种设设备(不含气瓶)总量()台")!!
        assertTrue(r.truncated)
        assertEquals(true, r.ambiguous)   // 两道题首行相同 → 歧义
    }

    @Test
    fun `两道题首行相同时判歧义而不是乱猜`() {
        val r = matcher.match("使用各类特种设备（不含气瓶）总量（  ）台以上")!!
        assertTrue("首行相同必须判歧义", r.ambiguous)
    }

    @Test
    fun `完整题干优先走原有相似度且不受截断逻辑干扰`() {
        val r = matcher.match("8.《化工和危险化学品生产经营企业重大生产安全事故隐患判定标准》自（ ）实施")!!
        assertEquals(true, r.byExact)
        assertEquals(false, r.ambiguous)
    }

    @Test
    fun `不相关短文本不命中`() {
        assertNull(matcher.match("完全无关的一条文本内容哦"))
        assertNull(matcher.match("已暂停"))
    }

    @Test
    fun `近似题在OCR有错字时判歧义而不是赌一个`() {
        // 精确命中唯一 → 不算歧义
        val exact = matcher.match("使用各类特种设备（不含气瓶）总量（  ）台以上（含20台）的使用单位应设置机构")!!
        assertEquals(true, exact.byExact)
        assertEquals(false, exact.ambiguous)

        // 末尾一个错字：与「50台」那道只差 1 个字，分数几乎相同 → closeRace。
        // 优化项5（题干匹配 v3.0）行为变更：屏幕题干**完整**且含「含20台」硬数字信号，
        // 第一名信号一致、第二名（50台）明确冲突 → 关键信号裁决为非歧义（不是赌，是证据）；
        // 真正不可区分的截断场景见「首行含OCR错字也能命中」——仍必须判歧义。
        val fuzzy = matcher.match("使用各类特种设备（不含气瓶）总量（  ）台以上（含20台）的使用单位应设置机钩")!!
        assertEquals(false, fuzzy.byExact)
        assertEquals("数字信号唯一一致应裁决为正题", false, fuzzy.ambiguous)
        assertEquals(bank[1].stem, fuzzy.question.stem)

        // 信号无区分度（屏幕不含 20/50）时保守判定不变
        val truncated = matcher.match("使用各类特种设备（不含气瓶）总量（  ）台以上")!!
        assertEquals("截断题干无数字信号 → 仍判歧义", true, truncated.ambiguous)
    }

    @Test
    fun `歧义结果能用屏幕选项消歧则自动作答`() {
        val decider = MatchDecider(matcher)
        val snap = com.local.quizassist.engine.NodeScreenParser.parse(
            listOf("使用各类特种设备（不含气瓶）总量（  ）台以上", "A. 20", "B. 30", "C. 40", "下一题")
        )!!
        // 两道题首行相同 → 歧义；但候选中只有「20台」那道的答案出现在屏幕选项里 → 唯一消歧
        val d = decider.decide(snap)
        assertTrue("应消歧为点击决策，实际=$d", d is FlowDecision.Click)
        assertEquals(listOf(0), (d as FlowDecision.Click).indices)
    }

    @Test
    fun `歧义且屏幕选项无法区分时转为Pause并列出候选`() {
        val decider = MatchDecider(matcher)
        // 屏幕选项里没有 20/50 → 无法消歧 → 暂停并展示候选
        val snap = com.local.quizassist.engine.NodeScreenParser.parse(
            listOf("使用各类特种设备（不含气瓶）总量（  ）台以上", "A. 甲", "B. 乙", "C. 丙", "下一题")
        )!!
        val d = decider.decide(snap)
        assertTrue("应暂停等待人工，实际=$d", d is FlowDecision.Pause)
        assertTrue("应列出多个候选", (d as FlowDecision.Pause).detail.size >= 2)
    }

    /** 真实题库全量回归：任意长度的首行前缀，要么命中本题，要么判歧义，绝不命中别的题 */
    @Test
    fun `真实题库首行截断绝不误匹配`() {
        val file = System.getProperty("quiz.bank")?.let { File(it) }?.takeIf { it.exists() }
        assumeTrue("题库不存在，跳过", file != null)
        val questions = MiniXlsxReader().read(file!!).flatMap { QuestionBankParser.parse(it.name, it.rows).questions }
        val m = QuestionMatcher(questions)
        var hit = 0; var ambiguous = 0; var wrong = 0; var miss = 0
        val wrongCases = mutableListOf<String>()
        for (q in questions) {
            for (len in 8..minOf(40, q.stem.length) step 2) {
                val prefix = q.stem.take(len)
                if (TextNormalizer.normalize(prefix).length < 8) continue
                val r = m.match(prefix)
                when {
                    r == null -> miss++
                    r.ambiguous -> ambiguous++
                    r.question === q -> hit++
                    else -> { wrong++; wrongCases += "「$prefix」→ 误配「${r.question.stem.take(20)}」" }
                }
            }
        }
        println("前缀回归：命中=$hit 歧义=$ambiguous 未命中=$miss 误配=$wrong")
        wrongCases.take(10).forEach { println("  ! $it") }
        assertEquals("存在误匹配: ${wrongCases.take(3)}", 0, wrong)
    }

    /** 今早真机日志里的 4 条真实截断题干，对真实题库的匹配结果 */
    @Test
    fun `真机截断题干对真实题库的匹配结果`() {
        val file = System.getProperty("quiz.bank")?.let { File(it) }?.takeIf { it.exists() }
        assumeTrue("题库不存在，跳过", file != null)
        val questions = MiniXlsxReader().read(file!!).flatMap { QuestionBankParser.parse(it.name, it.rows).questions }
        val m = QuestionMatcher(questions)
        // 今早真机日志里的 4 条真实截断题干
        val real = listOf(
            "2.判断意识、呼吸、脉搏,以确定患者心跳呼",
            "5.在心肺复苏过程中,应尽量减少中断胸外按",
            "7.使便用各类特种设设备(不含气瓶)总量()台",
            "8.《化工和危险化学品生产经营企业重大生产"
        )
        for (s in real) {
            val r = m.match(s)
            when {
                r == null -> println("「$s」→ 未命中")
                r.ambiguous -> println("「$s」→ 歧义(暂停)")
                else -> println("「$s」→ 命中「${r.question.stem}」 答案=${r.question.answerTexts} 分=${"%.2f".format(r.score)}")
            }
        }
        assertTrue("第 1 条应唯一命中", m.match(real[0])?.let { !it.ambiguous } == true)
        assertTrue("第 2 条应唯一命中", m.match(real[1])?.let { !it.ambiguous } == true)
        // 第 3、4 条：题库里各有多道题的**首行完全相同**，仅凭首行无法区分 → 必须判歧义
        assertTrue("第 3 条应判歧义", m.match(real[2])?.ambiguous == true)
        assertTrue("第 4 条应判歧义", m.match(real[3])?.ambiguous == true)
    }

    /** 诊断：真实题库中，仅凭「题干前 N 个字」会有多少题无法唯一确定 */
    @Test
    fun `真实题库首行可区分度统计`() {
        val file = System.getProperty("quiz.bank")?.let { File(it) }?.takeIf { it.exists() }
        assumeTrue("题库不存在，跳过", file != null)
        val questions = MiniXlsxReader().read(file!!).flatMap { QuestionBankParser.parse(it.name, it.rows).questions }
        val m = QuestionMatcher(questions)
        for (n in listOf(14, 18, 22, 26)) {
            var unique = 0; var ambiguous = 0; var miss = 0
            for (q in questions) {
                val prefix = q.stem.take(n)
                val r = m.match(prefix)
                when {
                    r == null -> miss++
                    r.ambiguous -> ambiguous++
                    else -> unique++
                }
            }
            println("题干前 $n 字：可唯一确定=$unique 歧义=$ambiguous 未命中=$miss 共=${questions.size}")
        }
    }

    @Test
    fun `相似题干场景能列出多个候选供人工判断`() {
        val cands = matcher.matchCandidates("使用各类特种设备（不含气瓶）总量（  ）台以上", limit = 3)
        assertTrue("应给出多个候选", cands.size >= 2)
        assertTrue("候选应含答案信息", cands.all { it.question.answerTexts.isNotEmpty() })
    }

    @Test
    fun `候选列表在真实题库上对歧义题干有效`() {
        val file = System.getProperty("quiz.bank")?.let { File(it) }?.takeIf { it.exists() }
        assumeTrue("题库不存在，跳过", file != null)
        val questions = MiniXlsxReader().read(file!!).flatMap { QuestionBankParser.parse(it.name, it.rows).questions }
        val m = QuestionMatcher(questions)
        val cands = m.matchCandidates("3.《化工和危险化学品生产经营企业重大生产", limit = 3)
        assertTrue("该题干在题库中有多道相似题，应列出候选", cands.size >= 2)
        println("候选示例：")
        cands.forEach { println("  ${"%.2f".format(it.score)} ${it.question.stem.take(30)} 答案=${it.question.answerTexts}") }
    }

    @Test
    fun `翻页只点一次且观察窗口足够长`() {
        // 真机实测：补点会导致连跳两题，所以只允许点一次
        assertEquals(1, FlowPolicy.TURN_MAX_RETRY)
        // 观察窗口（不含识别耗时）至少 5 秒，吸收页面/网络延迟
        assertTrue(FlowPolicy.TURN_POLL_INTERVAL_MS * FlowPolicy.TURN_POLL_TIMES >= 5000)
    }
}
