package com.local.quizassist

import com.local.quizassist.core.matcher.QuestionMatcher
import com.local.quizassist.core.model.BankOption
import com.local.quizassist.core.model.Question
import com.local.quizassist.core.model.QuestionType
import com.local.quizassist.engine.DefenseCounters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 优化项5（题干匹配 v3.0）：closeRace 僵局下的「数字串+否定词」关键信号裁决。
 * 只在完整相似度通道生效；一致者必须是第一名且唯一，否则不干预。
 */
class KeySignalDisambiguationTest {

    private fun q(stem: String) = Question(
        QuestionType.SINGLE, stem,
        listOf(BankOption('A', "对"), BankOption('B', "错")), "A", listOf("对")
    )

    @Test
    fun `数字差异closeRace-屏幕数字与第一名一致判非歧义`() {
        DefenseCounters.reset()
        val a = q("心肺复苏时胸外按压频率应为每分钟10-12次")
        val b = q("心肺复苏时胸外按压频率应为每分钟10-13次")
        val m = QuestionMatcher(listOf(a, b))
        // 屏幕为 A 版且带一个 OCR 错字（次→吹）：两候选都 ≥0.85 且分差 <0.05 → 旧逻辑 closeRace
        val r = m.match("5.心肺复苏时胸外按压频率应为每分钟10-12吹")!!
        assertEquals(a, r.question)
        assertFalse("数字信号唯一一致 → 应判非歧义", r.ambiguous)
        assertEquals(1, DefenseCounters.disambigKeySignal.get())
        DefenseCounters.reset()
    }

    @Test
    fun `否定词差异closeRace-应当vs不得可裁决`() {
        DefenseCounters.reset()
        val a = q("从业人员发现直接危及人身安全的紧急情况时不得停止作业撤离现场")
        val b = q("从业人员发现直接危及人身安全的紧急情况时应当停止作业撤离现场")
        val m = QuestionMatcher(listOf(a, b))
        val r = m.match("从业人员发现直接危及人身安全的紧怄情况时不得停止作业撤离现场")!!
        assertEquals(a, r.question)
        assertFalse("否定词信号唯一一致 → 应判非歧义", r.ambiguous)
        assertEquals(1, DefenseCounters.disambigKeySignal.get())
        DefenseCounters.reset()
    }

    @Test
    fun `关键信号无差异时不干预-保守歧义不变`() {
        DefenseCounters.reset()
        // 两候选数字/否定词完全相同（都含 20台、无否定词）→ 信号无区分度 → 维持歧义
        val a = q("某仓库应当配置20台灭火设备检查记录表台账")
        val b = q("某仓库应当配置20台灭火设备检验记录表台账")
        val m = QuestionMatcher(listOf(a, b))
        val r = m.match("某仓库应当配置20台灭火设备检在记录表台账")!!
        assertTrue("信号打平必须保持歧义（交消歧三通道）", r.ambiguous)
        assertEquals(0, DefenseCounters.disambigKeySignal.get())
        DefenseCounters.reset()
    }
}
