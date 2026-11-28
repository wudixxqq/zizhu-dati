package com.local.quizassist

import com.local.quizassist.core.matcher.QuestionMatcher
import com.local.quizassist.core.model.BankOption
import com.local.quizassist.core.model.Question
import com.local.quizassist.core.model.QuestionType
import com.local.quizassist.engine.MatchDecider
import com.local.quizassist.engine.model.FlowDecision
import com.local.quizassist.engine.model.ScreenSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 歧义处理回归：
 * - 候选题干要能被列出来（展示给用户）
 * - 若候选中恰好一条的答案出现在屏幕选项里 → 可安全消歧自动作答
 */
class AmbiguityResolveTest {

    private fun q(stem: String, ans: String, vararg opts: String) = Question(
        QuestionType.SINGLE, stem,
        opts.mapIndexed { i, t -> BankOption('A' + i, t) },
        ans, opts.filterIndexed { i, _ -> ans.contains('A' + i) }
    )

    // 首行相同的三道题（真机题库结构）
    private val bank = listOf(
        q("《化工和危险化学品生产经营企业重大生产安全事故隐患判定标准》自（ ）实施", "C", "2026.9.30", "2026.8.30", "2026.10.30"),
        q("特种作业人员未持证上岗，属于《化工和危险化学品生产经营企业重大生产安全事故隐患判定标准》情形", "A", "对", "错"),
        q("涉及危险化学品重大危险源的重大危险源管理，属于《化工和危险化学品生产经营企业重大生产安全事故隐患判定标准》", "A", "对", "错")
    )
    private val decider = MatchDecider(QuestionMatcher(bank))

    @Test
    fun `候选答案出现在屏幕选项时可唯一消歧`() {
        val snap = ScreenSnapshot(
            stem = "3.《化工和危险化学品生产经营企业重大生产",
            type = QuestionType.SINGLE,
            options = listOf(
                com.local.quizassist.engine.model.ScreenOption(0, "2026.9.30"),
                com.local.quizassist.engine.model.ScreenOption(1, "2026.8.30"),
                com.local.quizassist.engine.model.ScreenOption(2, "2026.10.30")
            ),
            hasNextButton = true,
            isSubmitScreen = false
        )
        val d = decider.decide(snap)
        assertTrue("应自动消歧为点击决策，实际=$d", d is FlowDecision.Click)
        assertEquals(listOf(2), (d as FlowDecision.Click).indices)
    }

    @Test
    fun `答案无法与屏幕选项对应时暂停并列出候选`() {
        // 屏幕选项是日期，候选都是「对/错」→ 无法消歧
        val snap = ScreenSnapshot(
            stem = "3.《化工和危险化学品生产经营企业重大生产",
            type = QuestionType.SINGLE,
            options = listOf(
                com.local.quizassist.engine.model.ScreenOption(0, "2026.9.30"),
                com.local.quizassist.engine.model.ScreenOption(1, "2026.8.30")
            ),
            hasNextButton = true,
            isSubmitScreen = false
        )
        val d = decider.decide(snap)
        assertTrue("应暂停等待人工，实际=$d", d is FlowDecision.Pause)
        val pause = d as FlowDecision.Pause
        assertTrue("应列出多个候选", pause.detail.size >= 2)
        assertTrue("候选应含题干片段", pause.detail.any { it.contains("候选") })
    }

    @Test
    fun `多条候选都能对上且答案一致时按共识作答`() {
        // P1 行为变更（docs/judge-ambiguity-investigation.md 修复2）：
        // 两个候选答案都是「对」，屏幕 [对,错]——无论正题是哪道点击目标相同，
        // 歧义不影响作答 → 按共识直接点击，不再无谓暂停。
        val bank2 = listOf(
            q("某某规定安全生产管理的第一责任人是（ ）", "A", "对", "错"),
            q("某某规定安全生产管理的第二责任人是（ ）", "A", "对", "错")
        )
        val decider2 = MatchDecider(QuestionMatcher(bank2))
        val snap = ScreenSnapshot(
            stem = "某某规定安全生产管理的责任人",
            type = QuestionType.SINGLE,
            options = listOf(
                com.local.quizassist.engine.model.ScreenOption(0, "对"),
                com.local.quizassist.engine.model.ScreenOption(1, "错")
            ),
            hasNextButton = true,
            isSubmitScreen = false
        )
        val d = decider2.decide(snap)
        assertTrue("答案共识 → 应直接点击，实际=$d", d is FlowDecision.Click)
        assertEquals(listOf(0), (d as FlowDecision.Click).indices)
    }

    @Test
    fun `真机q69-同前缀判断题族答案共识不再PAUSE`() {
        // 真机 10:32:30：截断题干命中 3 道「涉及重点监管的危险化工工艺生产装置…」判断题，
        // 答案全部「对」→ 共识点击「正确」
        fun judge(stem: String) = Question(
            QuestionType.JUDGE, stem,
            listOf(BankOption('A', "正确"), BankOption('B', "错误")), "A", listOf("对")
        )
        val bank = listOf(
            judge("涉及重点监管的危险化工工艺生产装置、构成重大危险源的生产装置或储存设施的安全联锁摘除未履行审批手续或不符合国家有关标准要求的，应判定为重大事故隐患"),
            judge("涉及重点监管的危险化工工艺生产装置未实现紧急停车功能；紧急停车系统未投入使用或功能失效，属于重大事故隐患判定情形"),
            judge("涉及重点监管的危险化工工艺生产装置、构成重大危险源的生产装置或储存设施未实现自动化控制；装备的自动化控制功能缺失，应判定为重大事故隐患")
        )
        val decider = MatchDecider(QuestionMatcher(bank))
        val snap = ScreenSnapshot(
            stem = "69.涉及重点监管的危险化工工艺生产装置、构成",
            type = QuestionType.JUDGE,
            options = listOf(
                com.local.quizassist.engine.model.ScreenOption(0, "正确"),
                com.local.quizassist.engine.model.ScreenOption(1, "错误")
            ),
            hasNextButton = true,
            isSubmitScreen = false
        )
        val d = decider.decide(snap)
        assertTrue("3 候选答案全「对」→ 共识点击，实际=$d", d is FlowDecision.Click)
        assertEquals(listOf(0), (d as FlowDecision.Click).indices)
    }

    @Test
    fun `真机q87-判断题同义词命中唯一最大消歧`() {
        // 真机场景（10:41:21）：截断的判断题题干同时覆盖正题(JUDGE,答案=对)与
        // 施行日期单选题(答案=2026.9.30)；屏幕选项[正确,错误]。
        // P0 前：hits 用简单包含，「对」⊄「正确」→ 两候选命中都 0 → PAUSE；
        // P0 后：hits 复用 ScreenOptionMatcher（对→正确 同义映射）→ 正题1、日期题0 → 唯一最大 → CLICK
        val bank = listOf(
            Question(
                QuestionType.JUDGE,
                "液氨充装未使用万向管道充装系统，属于《化工和危险化学品生产经营企业重大生产安全事故隐患判定准则》中规定的重大事故隐患判定情形",
                listOf(BankOption('A', "正确"), BankOption('B', "错误")), "A", listOf("对")
            ),
            Question(
                QuestionType.SINGLE,
                "液氨充装未使用万向管道充装系统，属于《化工和危险化学品生产经营企业重大生产安全事故隐患判定标准》",
                listOf(BankOption('A', "2025.1.1"), BankOption('B', "2026.9.30")), "B", listOf("2026.9.30")
            )
        )
        val decider = MatchDecider(QuestionMatcher(bank))
        val snap = ScreenSnapshot(
            stem = "87.液氨充装未使用万向管道充装系统，属于《化工和危险化学品生产经营企业重大生产安全事故隐患",
            type = QuestionType.JUDGE,
            options = listOf(
                com.local.quizassist.engine.model.ScreenOption(0, "正确"),
                com.local.quizassist.engine.model.ScreenOption(1, "错误")
            ),
            hasNextButton = true,
            isSubmitScreen = false
        )
        val d = decider.decide(snap)
        assertTrue("判断题同义词应使正题唯一命中，实际=$d", d is FlowDecision.Click)
        assertEquals("应点「正确」", listOf(0), (d as FlowDecision.Click).indices)
    }

    @Test
    fun `P2题型过滤-判断题候选不再混入单选题且无需消歧`() {
        val bank = listOf(
            Question(
                QuestionType.JUDGE,
                "液氨充装未使用万向管道充装系统，属于《化工和危险化学品生产经营企业重大生产安全事故隐患判定准则》中规定的重大事故隐患判定情形",
                emptyList(), "A", listOf("对")
            ),
            Question(
                QuestionType.SINGLE,
                "液氨充装未使用万向管道充装系统，属于《化工和危险化学品生产经营企业重大生产安全事故隐患判定标准》",
                listOf(BankOption('A', "2025.1.1"), BankOption('B', "2026.9.30")), "B", listOf("2026.9.30")
            )
        )
        val m = QuestionMatcher(bank)
        val r = m.match(
            "87.液氨充装未使用万向管道充装系统，属于《化工和危险化学品生产经营企业重大生产安全事故隐患",
            QuestionType.JUDGE
        )!!
        assertEquals("候选应只剩判断题", QuestionType.JUDGE, r.question.type)
        assertFalse("同题型唯一包含 → 不再判歧义", r.ambiguous)
    }

    @Test
    fun `P2题型过滤安全回退-题型误判不漏题`() {
        // 正题实为 SINGLE，屏幕题型被误推断为 JUDGE：
        // 同题型池无匹配 → 必须回退全量并命中正题，绝不返回 null
        val single = Question(
            QuestionType.SINGLE,
            "特种设备使用单位应当对其使用的特种设备进行经常性维护保养和定期自行检查，并作出记录。（ ）",
            listOf(BankOption('A', "对"), BankOption('B', "错")), "A", listOf("对")
        )
        val m = QuestionMatcher(listOf(single))
        val r = m.match("99.特种设备使用单位应当对其使用的特种设备进行经常性维护保养和定期自行检查", QuestionType.JUDGE)
        assertTrue("应通过回退命中 SINGLE 正题", r != null && r.question.type == QuestionType.SINGLE)
    }

    // ---------- 方案A：命中数唯一最大消歧（真机 q48 场景复算） ----------

    private fun multi(stem: String, vararg answers: String) = Question(
        QuestionType.MULTIPLE, stem,
        answers.mapIndexed { i, t -> BankOption('A' + i, t) },
        (0 until answers.size).joinToString("") { ('A' + it).toString() },
        answers.toList()
    )

    /** 真机题库同模板家族 5 员（题干/答案取自 question_bank.db 实际条目） */
    private val famBank = listOf(
        multi("锅炉有下列哪些情形之一仍继续使用的,应判定为重大事故隐患？",
            "定期检验的检验结论为“不符合要求”", "热工仪表失效或控制电(气)源中断,导致无法监视、调整主要运行参数",
            "安全阀(爆破片装置)缺失或失效", "系统报警装置缺失或失效", "联锁保护装置缺失或失效", "熄火保护装置缺失或失效"),
        multi("压力容器有下列哪些情形之一仍继续使用的,应判定为重大事故隐患?",
            "定期检验的检验结论为“不符合要求”", "固定式压力容器改做移动式压力容器使用",
            "固定式压力容器、移动式压力容器的安全阀、爆破片装置、紧急切断装置缺失或失效",
            "快开门式压力容器的快开安全保护联锁装置缺失或失效"),
        multi("电梯有下列哪些情形之一仍继续使用的,应判定为重大事故隐患？",
            "定期检验的检验结论为“不合格”", "乘客与载货电梯门锁安全回路被短接", "限速器-安全钳联动试验失效"),
        multi("起重机械有下列哪些情形之一仍继续使用的,应判定为重大事故隐患？",
            "未经首次检验", "定期检验(含首次检验)的检验结论为“不合格”", "急停开关缺失或失效",
            "起重量限制器、起重力矩限制器、防坠安全器缺失或失效", "室外工作的轨道式起重机械抗风防滑装置缺失或失效"),
        multi("场(厂)内专用机动车辆有下列哪些情形之一仍继续使用的,应判定为重大事故隐患？",
            "定期检验的检验结论为“不合格”", "电动车辆电源紧急切断装置缺失或失效",
            "制动(包括行车、驻车)装置缺失或失效", "观光列车的牵引连接装置及其二次保护装置缺失或失效",
            "非公路用旅游观光车辆超过最大行驶坡度使用")
    )

    @Test
    fun `真机q48-同模板偶然命中不再阻塞唯一最大消歧`() {
        val decider = MatchDecider(QuestionMatcher(famBank))
        // 题干为解析层截断后的首行（方案B未实施，截断仍存在——方案A必须独立成立）
        val snap = ScreenSnapshot(
            stem = "48.电梯有下列哪些情形之一仍继续使用的，应",
            type = QuestionType.MULTIPLE,
            options = listOf(
                com.local.quizassist.engine.model.ScreenOption(0, "定期检验的检验结论为“不合格"),
                com.local.quizassist.engine.model.ScreenOption(1, "乘客与载货电梯门锁安全回路被短接"),
                com.local.quizassist.engine.model.ScreenOption(2, "限速器-安全钳联动试验失效")
            ),
            hasNextButton = true,
            isSubmitScreen = false
        )
        val d = decider.decide(snap)
        assertTrue("电梯命中3/场车偶然命中1 → 应唯一消歧为点击，实际=$d", d is FlowDecision.Click)
        val click = d as FlowDecision.Click
        assertEquals("应点全部三个选项", listOf(0, 1, 2), click.indices)
    }

    @Test
    fun `命中数并列最大时仍暂停`() {
        // 两个同模板候选各有 2 条答案命中屏幕 → 证据强度相同 → 保守暂停
        val bank2 = listOf(
            multi("甲类设备有下列哪些情形之一仍继续使用的应判定为重大隐患？",
                "检验结论不合格", "安全阀缺失或失效", "联锁装置缺失"),
            multi("乙类设备有下列哪些情形之一仍继续使用的应判定为重大隐患？",
                "检验结论不合格", "安全阀缺失或失效", "紧急切断装置缺失")
        )
        val decider = MatchDecider(QuestionMatcher(bank2))
        val snap = ScreenSnapshot(
            stem = "甲类设备有下列哪些情形之一仍继续使用的应判定",
            type = QuestionType.MULTIPLE,
            options = listOf(
                com.local.quizassist.engine.model.ScreenOption(0, "检验结论不合格"),
                com.local.quizassist.engine.model.ScreenOption(1, "安全阀缺失或失效"),
                com.local.quizassist.engine.model.ScreenOption(2, "联锁装置缺失")
            ),
            hasNextButton = true,
            isSubmitScreen = false
        )
        val d = decider.decide(snap)
        // 甲 3/3 命中、乙 2/3 → 唯一最大（3>2）→ 应消歧为甲
        assertTrue("甲命中3条唯一最大 → 应点击，实际=$d", d is FlowDecision.Click)

        // 并列场景：屏幕只有两条共同答案 → 甲乙都命中2 → 暂停
        val snap2 = snap.copy(options = listOf(
            com.local.quizassist.engine.model.ScreenOption(0, "检验结论不合格"),
            com.local.quizassist.engine.model.ScreenOption(1, "安全阀缺失或失效")
        ))
        assertTrue("并列最大命中应暂停，实际=${decider.decide(snap2)}", decider.decide(snap2) is FlowDecision.Pause)
    }
}
