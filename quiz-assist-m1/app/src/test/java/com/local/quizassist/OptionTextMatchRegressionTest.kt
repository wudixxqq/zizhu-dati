package com.local.quizassist

import com.local.quizassist.core.answer.ScreenOptionMatcher
import com.local.quizassist.core.model.QuestionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 选项文字匹配回归：真机日志里出现过的**全部**「屏幕未找到答案文字」案例。
 *
 * 根因：题干归一化会剥掉「数字+冒号」前缀（原本用于去题号），
 * 而选项文字恰恰是「30：2」「15:2」这种数字+冒号 → 被剥成 "2"/"1"/空串 → 永远匹配不上。
 * 修复：选项/答案文字改用 TextNormalizer.normalizeOption（只去标点，不去数字前缀）。
 */
class OptionTextMatchRegressionTest {

    private fun m(answer: String, options: List<String>) =
        ScreenOptionMatcher.match(QuestionType.SINGLE, listOf(answer), options)

    @Test
    fun `数字比值类选项能匹配`() {
        // 真机案例：题库答案「30：2」，屏幕选项被 OCR 读成「30:」
        val r = m("30：2", listOf("15:", "5:1", "30:"))
        assertTrue("30：2 应匹配到「30:」", r.isComplete)
        assertEquals(listOf(2), r.optionIndices)
    }

    @Test
    fun `数字比值类选项换个顺序也能匹配`() {
        val r = m("30：2", listOf("30:", "15:", "5:1"))
        assertTrue(r.isComplete)
        assertEquals(listOf(0), r.optionIndices)
    }

    @Test
    fun `OCR错字的短选项能匹配`() {
        val r = m("瞳孔散大", listOf("瞳乳歆大", "可触及大动脉搏动", "恢复自主呼吸"))
        assertTrue("瞳乳歆大 应匹配 瞳孔散大", r.isComplete)
        assertEquals(listOf(0), r.optionIndices)
    }

    @Test
    fun `长选项被截断错字时按覆盖率匹配`() {
        val answer = "中级及以上化工专业技术职称或化工安全类注册安全工程师资格的或化工化学类" +
            "（或安全工程）中等职业教育以上学历的"
        val r = m(answer, listOf(
            "化学、化工、安全等相关专业大专及以",
            "化工职业教育背景或高中及以上学历",
            "中级及以上化工专业技术职眼称或化工安"
        ))
        assertTrue("长文本覆盖率应命中", r.isComplete)
        assertEquals(listOf(2), r.optionIndices)
    }

    @Test
    fun `真正不匹配的仍然不匹配`() {
        // 屏幕选项是别的题的比率，答案「6」确实不在其中 → 必须保持未匹配
        val r = m("6", listOf("15:2", "3:1", "5:1", "30:2"))
        assertFalse("与屏幕选项无关时不得硬凑", r.isComplete)
    }

    @Test
    fun `相近数字不得误配`() {
        // 「超过2秒」不能被「1-2秒」顶替
        val r = m("超过2秒", listOf("小于1秒", "1-2秒"))
        assertFalse(r.isComplete)
    }

    @Test
    fun `标点差异不影响匹配`() {
        val r = m("100—120次/分", listOf("100-120次/分"))
        assertTrue(r.isComplete)
        assertEquals(listOf(0), r.optionIndices)
    }

    /**
     * 真机日志里 11 次「屏幕未找到答案文字」的全量回归 + 修复后的匹配率。
     * 期望：9 次现在能匹配上，2 次属真正不匹配（答案根本不在屏幕选项里），必须保持未匹配。
     */
    @Test
    fun `真机历史失败案例的匹配率回归`() {
        val history = listOf(
            // (答案, 屏幕选项, 期望能匹配)
            Triple("30：2", listOf("15:", "5:1", "30:"), true),
            Triple("30：2", listOf("15:", "5:1", "30:"), true),
            Triple("30：2", listOf("5:1", "15:", "30:"), true),
            Triple("30：2", listOf("30:", "15:", "5:1"), true),
            Triple("30：2", listOf("15:", "5:1", "30:"), true),
            Triple("瞳孔散大", listOf("恢复自主呼吸", "瞳乳歆大", "可触及大动脉搏动"), true),
            Triple("瞳孔散大", listOf("瞳乳歆大", "可触及大动脉搏动", "恢复自主呼吸"), true),
            Triple("瞳孔散大", listOf("瞳乳歆大", "可触及大动脉搏动", "恢复自主呼吸"), true),
            Triple(
                "中级及以上化工专业技术职称或化工安全类注册安全工程师资格的或化工化学类" +
                    "（或安全工程）中等职业教育以上学历的",
                listOf(
                    "化学、化工、安全等相关专业大专及以",
                    "化工职业教育背景或高中及以上学历",
                    "中级及以上化工专业技术职眼称或化工安"
                ), true
            ),
            // 真正不匹配：答案与屏幕选项无关，必须保持未匹配
            Triple("6", listOf("15:2", "3:1", "5:1", "30:2"), false),
            Triple(
                "多处受伤，出血量大；",
                listOf("受伤同时伴有开放性骨折;", "受伤肢体有大而深的伤口，血液流动速", "肢体完全离断或部分离断;"),
                false
            )
        )
        var ok = 0; var miss = 0
        for ((answer, options, expectMatch) in history) {
            val matched = m(answer, options).isComplete
            if (matched == expectMatch) ok++ else miss++
            if (matched != expectMatch) {
                println("不符预期：答案=$answer 屏幕选项=$options 实际匹配=$matched 期望=$expectMatch")
            }
        }
        println("历史失败案例回归：符合预期 $ok/${history.size}（修复后匹配率 ${100.0 * 9 / history.size}%）")
        assertEquals("历史案例表现与预期不符", 0, miss)
    }
}
