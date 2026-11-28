package com.local.quizassist

import com.local.quizassist.core.answer.ScreenOptionMatcher
import com.local.quizassist.core.matcher.QuestionMatcher
import com.local.quizassist.core.model.BankOption
import com.local.quizassist.core.model.Question
import com.local.quizassist.core.model.QuestionType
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
 * P1 唯一性校验（docs/option-conflict-investigation.md 匹配器维度）：
 * 「答案文字命中多个屏幕选项」的贪心一对一分配。
 *
 * 根因：主循环每个答案独立取 argmax，无一对一约束——答案含共同特征字段
 * （如两条都含「缺失或失效」）时多答案同时抢占同一选项 → conflict → PAUSE。
 * 修复：碰撞时按 (答案,选项,分数) 全局降序贪心重分配；
 * 能完整分配 → 消解为唯一点击；不能 → 保持 conflict（PAUSE 保守原则不变）。
 */
class ScreenOptionUniqueAssignTest {

    // ---------- 场景1：共同特征字段多命中 → 一对一消解 ----------

    @Test
    fun `共同特征字段多命中-一对一分配消解为唯一点击`() {
        // 答案「物品混放」是两条屏幕选项的共同子串：
        //   「甲类物品混放」(0.957) 、「物品混放导致火灾」(0.95) → 旧实现两条答案都抢 idx=0 → conflict
        val r = ScreenOptionMatcher.match(
            QuestionType.MULTIPLE,
            listOf("物品混放", "甲类物品混放"),
            listOf("甲类物品混放", "物品混放导致火灾")
        )
        assertTrue("应消解为完整匹配", r.isComplete)
        assertFalse("不应再有 conflict", r.conflict)
        assertTrue("应标记为一对一分配消解", r.uniquelyAssigned)
        // 每答案唯一落位：「甲类物品混放」精确=1.0 占 idx0，「物品混放」让位到 idx1
        val byAnswer = r.matches.associate { it.answerText to it.optionIndex }
        assertEquals(0, byAnswer["甲类物品混放"])
        assertEquals(1, byAnswer["物品混放"])
        assertEquals(listOf(0, 1), r.optionIndices)
    }

    @Test
    fun `一对一分配后每选项至多一个答案`() {
        val r = ScreenOptionMatcher.match(
            QuestionType.MULTIPLE,
            listOf("物品混放", "甲类物品混放"),
            listOf("甲类物品混放", "物品混放导致火灾")
        )
        val idxs = r.matches.map { it.optionIndex }
        assertEquals("选项不得被多答案共用", idxs.size, idxs.distinct().size)
        assertEquals("答案数与匹配数一致", 2, r.matches.size)
    }

    // ---------- 场景2：真不可分配 → 仍保持 conflict（PAUSE 保守不变） ----------

    @Test
    fun `无备选选项时保持conflict暂停`() {
        // 「缺失或失效」只能落在 idx0（与另一答案碰撞），idx1 完全无关 → 无法完整分配
        val r = ScreenOptionMatcher.match(
            QuestionType.MULTIPLE,
            listOf("安全附件缺失或失效", "缺失或失效"),
            listOf("安全附件缺失或失效", "未设置专人管理")
        )
        assertTrue("无法完整分配必须保持 conflict", r.conflict)
        assertFalse(r.isComplete)
        assertFalse(r.uniquelyAssigned)
    }

    @Test
    fun `题库重复答案无备选时仍conflict`() {
        // MatcherTest 既有场景的镜像：重复答案 + 无第二落点 → 保守 PAUSE 不变
        val r = ScreenOptionMatcher.match(
            QuestionType.MULTIPLE,
            listOf("消除烧伤原因", "消除烧伤原因"),
            listOf("消除烧伤原因", "其他选项")
        )
        assertTrue(r.conflict)
        assertFalse(r.isComplete)
    }

    @Test
    fun `备选选项分数低于阈值时不得硬凑`() {
        // idx1 与「物品混放」毫无共同字 → LCS=0 远低于阈值 → 宁可 conflict 也不乱点
        val r = ScreenOptionMatcher.match(
            QuestionType.MULTIPLE,
            listOf("物品混放", "甲类物品混放"),
            listOf("甲类物品混放", "完全无关的选项")
        )
        assertTrue(r.conflict)
        assertFalse(r.isComplete)
    }

    // ---------- 场景3：等分并列 → 确定性分配且点击集合唯一 ----------

    @Test
    fun `等分并列-确定性分配点击集合唯一`() {
        // 两条相同答案对两条等分选项：互换不改变点击集合 {0,1}
        val r1 = ScreenOptionMatcher.match(
            QuestionType.MULTIPLE,
            listOf("物品混放", "物品混放"),
            listOf("甲类物品混放", "乙类物品混放")
        )
        val r2 = ScreenOptionMatcher.match(
            QuestionType.MULTIPLE,
            listOf("物品混放", "物品混放"),
            listOf("甲类物品混放", "乙类物品混放")
        )
        assertTrue(r1.isComplete)
        assertEquals("两次运行结果必须一致（确定性）", r1.matches, r2.matches)
        assertEquals(listOf(0, 1), r1.optionIndices)
    }

    // ---------- 场景4：既有正确匹配不被惊扰 ----------

    @Test
    fun `无冲突时行为与旧实现完全一致`() {
        val r = ScreenOptionMatcher.match(
            QuestionType.MULTIPLE,
            listOf("瞳孔散大", "超过2秒"),
            listOf("超过2秒", "瞳乳歆大", "恢复自主呼吸")
        )
        assertFalse(r.uniquelyAssigned)
        assertTrue(r.isComplete)
        assertEquals(listOf(0, 1), r.optionIndices)
    }

    @Test
    fun `碰撞组外的模糊匹配保持原位`() {
        // 「瞳孔散大」靠模糊兜底独占 idx0（0.5 档，不在碰撞组）；
        // 「物品混放」与「甲类物品混放」在 idx1 碰撞 → 重分配只在碰撞组内进行，
        // 模糊匹配的答案不被惊扰、不被硬拆。
        val r = ScreenOptionMatcher.match(
            QuestionType.MULTIPLE,
            listOf("瞳孔散大", "物品混放", "甲类物品混放"),
            listOf("瞳乳歆大", "甲类物品混放", "物品混放导致火灾")
        )
        assertTrue("碰撞消解后应完整匹配", r.isComplete)
        assertEquals(
            "模糊匹配的「瞳孔散大」应保持 idx0 原位", 0,
            r.matches.first { it.answerText == "瞳孔散大" }.optionIndex
        )
        assertEquals(listOf(0, 1, 2), r.optionIndices)
    }

    // ---------- 场景5：MatchDecider 端到端（修复前 conflict PAUSE → 修复后 Click） ----------

    @Test
    fun `端到端-共同特征字段题产出唯一点击而非暂停`() {
        val bank = listOf(
            Question(
                QuestionType.MULTIPLE,
                "以下哪些情形应判定为重大事故隐患？",
                listOf(
                    BankOption('A', "甲类物品混放"),
                    BankOption('B', "物品混放导致火灾"),
                    BankOption('C', "无关干扰项")
                ),
                "AB",
                listOf("物品混放", "甲类物品混放")
            )
        )
        val snap = ScreenSnapshot(
            stem = "以下哪些情形应判定为重大事故隐患？",
            type = QuestionType.MULTIPLE,
            options = listOf(
                ScreenOption(0, "甲类物品混放", "A", center = Point(300, 900)),
                ScreenOption(1, "物品混放导致火灾", "B", center = Point(300, 1000)),
                ScreenOption(2, "无关干扰项", "C", center = Point(300, 1100))
            ),
            hasNextButton = true,
            isSubmitScreen = false
        )
        val d = MatchDecider(QuestionMatcher(bank)).decide(snap)
        println("端到端决策 = $d")
        assertTrue("应产出点击（修复前为 conflict PAUSE），实际=$d", d is FlowDecision.Click)
        assertEquals(listOf(0, 1), (d as FlowDecision.Click).indices)
    }
}
