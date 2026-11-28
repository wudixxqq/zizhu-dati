package com.local.quizassist

import com.local.quizassist.core.matcher.QuestionMatcher
import com.local.quizassist.core.model.BankOption
import com.local.quizassist.core.model.Question
import com.local.quizassist.core.model.QuestionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 匹配器回归：OCR 题干可能比题库题干**更长**（尾部多读了噪声）。
 * 真机实测：「19.下列哪项不是心肺复苏成功的指标[1。(VPN」→ 之前被判未收录。
 */
class MatcherCoverageBothWaysTest {

    private val bank = listOf(
        Question(
            QuestionType.SINGLE,
            "下列哪项不是心肺复苏成功的指标[  ]。（  ）",
            listOf(
                BankOption('A', "恢复自主呼吸"),
                BankOption('B', "瞳孔散大"),
                BankOption('C', "可触及大动脉搏动")
            ),
            "B", listOf("瞳孔散大")
        ),
        Question(
            QuestionType.SINGLE,
            "心脏骤停发生后，在（ ）内，患者即会意识丧失，突然倒地。",
            listOf(
                BankOption('A', "10秒"),
                BankOption('B', "15秒"),
                BankOption('C', "20秒"),
                BankOption('D', "25秒")
            ),
            "A", listOf("10秒")
        )
    )
    private val matcher = QuestionMatcher(bank)

    @Test
    fun `OCR题干更长时也能命中`() {
        val r = matcher.match("19.下列哪项不是心肺复苏成功的指标[1。(VPN")
        assertNotNull("OCR 多读尾部噪声时不应漏判", r)
        assertEquals("下列哪项不是心肺复苏成功的指标[  ]。（  ）", r!!.question.stem)
    }

    @Test
    fun `OCR题干更短时也能命中`() {
        val r = matcher.match("12.心脏骤停发生后,")
        assertNotNull("只截到首行短句时不应漏判", r)
        assertTrue(r!!.question.stem.startsWith("心脏骤停发生后"))
    }

    @Test
    fun `完全无关的题干仍然不命中`() {
        assertNull(matcher.match("今天天气真不错啊哈哈"))
        assertNull(matcher.match("ab"))
    }

    @Test
    fun `短题干命中多题时判歧义而非乱猜`() {
        val m2 = QuestionMatcher(
            listOf(
                Question(QuestionType.SINGLE, "心脏骤停发生后立即开始心肺复苏", listOf(BankOption('A', "x")), "A", listOf("x")),
                Question(QuestionType.SINGLE, "心脏骤停发生后立即拨打120", listOf(BankOption('A', "y")), "A", listOf("y"))
            )
        )
        val r = m2.match("心脏骤停发生后")
        assertNotNull(r)
        assertTrue("短题干应判歧义", r!!.ambiguous)
    }
}
