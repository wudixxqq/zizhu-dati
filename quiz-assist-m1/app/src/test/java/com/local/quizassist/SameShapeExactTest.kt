package com.local.quizassist

import com.local.quizassist.core.matcher.QuestionMatcher
import com.local.quizassist.core.model.BankOption
import com.local.quizassist.core.model.Question
import com.local.quizassist.core.model.QuestionType
import com.local.quizassist.data.db.QuestionDao
import com.local.quizassist.data.db.QuestionEntity
import com.local.quizassist.data.import.QuestionBankImporter
import com.local.quizassist.engine.DefenseCounters
import com.local.quizassist.engine.MatchDecider
import com.local.quizassist.engine.model.FlowDecision
import com.local.quizassist.engine.model.ScreenOption
import com.local.quizassist.engine.model.ScreenSnapshot
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 优化项4（题干匹配 v3.0）：exactIndex 同形覆盖修复。
 *
 * 归一化剥离全部标点后，「…30日。」与「…30日?」这类仅标点区分的题得到相同 key。
 * 旧实现 toMap() 后者静默覆盖前者 → 屏幕出现被覆盖那道时必然卡死；
 * 现在精确通道命中 size>1 → ambiguous=true → 交消歧三通道按屏幕选项区分。
 */
class SameShapeExactTest {

    private fun single(stem: String, ans: String, vararg opts: String) = Question(
        QuestionType.SINGLE, stem,
        opts.mapIndexed { i, t -> BankOption('A' + i, t) },
        ans, opts.filterIndexed { i, _ -> ans.contains('A' + i) }
    )

    /** 同形不同答案的两道题（归一化后完全相同） */
    private val twin = listOf(
        single("某压力容器定期检验周期为30日。", "A", "30日", "60日"),
        single("某压力容器定期检验周期为30日?", "B", "30日", "60日")
    )

    @Test
    fun `同形多题精确命中判歧义不再静默覆盖`() {
        val m = QuestionMatcher(twin)
        val r = m.match("7.某压力容器定期检验周期为30日。")!!
        assertTrue("精确通道应命中", r.byExact)
        assertTrue("同形多题必须判歧义", r.ambiguous)
        assertEquals(2, m.matchCandidates("某压力容器定期检验周期为30日。", limit = 10).size)
    }

    @Test
    fun `同形题靠屏幕选项唯一消歧产出点击`() {
        DefenseCounters.reset()
        val decider = MatchDecider(QuestionMatcher(twin))
        val snap = ScreenSnapshot(
            stem = "7.某压力容器定期检验周期为30日。",
            type = QuestionType.SINGLE,
            options = listOf(ScreenOption(0, "30日"), ScreenOption(1, "60日")),
            hasNextButton = true,
            isSubmitScreen = false
        )
        val d = decider.decide(snap)
        // 两候选答案都能对上屏幕选项（A 答 30日 / B 答 60日）→ 命中数并列 1=1，
        // 得分并列 1.00=1.00 → 无法唯一确定 → 保守暂停（绝不错点）
        assertTrue("命中数与得分都并列 → 应暂停，实际=$d", d is FlowDecision.Pause)
        assertEquals(1, DefenseCounters.exactSameShape.get())
        DefenseCounters.reset()
    }

    @Test
    fun `同形题答案仅一题能对上屏幕时自动消歧`() {
        // 屏幕选项只有 60日/90日：候选 A 答案「30日」不在屏幕（命中0），
        // 候选 B 答案「60日」命中1 → 唯一最大 → 按 B 点击
        val decider = MatchDecider(QuestionMatcher(twin))
        val snap = ScreenSnapshot(
            stem = "某压力容器定期检验周期为30日。",
            type = QuestionType.SINGLE,
            options = listOf(ScreenOption(0, "60日"), ScreenOption(1, "90日")),
            hasNextButton = true,
            isSubmitScreen = false
        )
        val d = decider.decide(snap)
        assertTrue("应消歧为点击，实际=$d", d is FlowDecision.Click)
        assertEquals(listOf(0), (d as FlowDecision.Click).indices)
    }

    @Test
    fun `同形题答案一致时按共识直接作答`() {
        val sameAns = listOf(
            single("某装置安全联锁应每半年测试一次。", "A", "每半年", "每年"),
            single("某装置安全联锁应每半年测试一次?", "A", "每半年", "每年")
        )
        val decider = MatchDecider(QuestionMatcher(sameAns))
        val snap = ScreenSnapshot(
            stem = "某装置安全联锁应每半年测试一次。",
            type = QuestionType.SINGLE,
            options = listOf(ScreenOption(0, "每半年"), ScreenOption(1, "每年")),
            hasNextButton = true,
            isSubmitScreen = false
        )
        val d = decider.decide(snap)
        assertTrue("点击目标一致 → 共识作答，实际=$d", d is FlowDecision.Click)
        assertEquals(listOf(0), (d as FlowDecision.Click).indices)
    }

    @Test
    fun `导入保留同形不同答案并告警_完全重复仍去重`() = runBlocking {
        val text = """
            1.某压力容器定期检验周期为30日。(A)
            A.30日
            B.60日

            2.某压力容器定期检验周期为30日？(B)
            A.30日
            B.60日

            3.某压力容器定期检验周期为30日。(A)
            A.30日
            B.60日

            4.独立题目测试。(B)
            A.甲
            B.乙
        """.trimIndent()
        val file = File.createTempFile("same-shape", ".txt").apply {
            writeText(text, Charsets.UTF_8)
            deleteOnExit()
        }
        val dao = FakeImportDao()
        val report = QuestionBankImporter(dao).import(file)
        // 第1、2题同形不同答案 → 都保留 + 1 条告警；第3题与第1题完全同内容 → 去重
        assertEquals(3, report.imported)
        assertEquals(1, report.duplicates)
        assertEquals(1, report.warnings.size)
        assertTrue(report.warnings[0].contains("同形"))
    }

    private class FakeImportDao : QuestionDao {
        val rows = mutableListOf<QuestionEntity>()
        override suspend fun insertAll(questions: List<QuestionEntity>) { rows += questions }
        override suspend fun clear() = rows.clear()
        override suspend fun getAll(): List<QuestionEntity> = rows.toList()
        override suspend fun count(): Int = rows.size
    }
}
