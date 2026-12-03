package com.local.quizassist

import com.local.quizassist.core.matcher.QuestionMatcher
import com.local.quizassist.core.model.BankOption
import com.local.quizassist.core.model.Question
import com.local.quizassist.core.model.QuestionType
import com.local.quizassist.engine.DefenseCounters
import com.local.quizassist.engine.MatchDecider
import com.local.quizassist.engine.model.FlowDecision
import com.local.quizassist.engine.model.ScreenOption
import com.local.quizassist.engine.model.ScreenSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 优化项3（题干匹配 v3.0）：零命中时的选项反查救援。
 * 题干三通道全灭（严重错字+首部噪声）即将 Skip 时，全库唯一「答案完整命中屏幕选项」
 * 且题干有基础字符交集（≥0.45）的题才采纳；多解/无解/纯巧合一律维持 Skip。
 */
class ZeroHitRescueTest {

    private val q1 = Question(
        QuestionType.SINGLE, "乙炔瓶与明火的距离一般不得小于10米",
        listOf(BankOption('A', "8米"), BankOption('B', "10米"), BankOption('C', "15米")),
        "B", listOf("10米")
    )
    /** 答案不在屏幕上的干扰题（不得成为第二解） */
    private val q2 = Question(
        QuestionType.SINGLE, "氧气瓶储存间的照明应使用防爆灯具",
        listOf(BankOption('A', "防爆灯具"), BankOption('B', "普通灯具")),
        "B", listOf("普通灯具")
    )

    /** 严重脏帧：前 6 字全是噪声 + 多处错字 → 三通道全灭 */
    private val dirtyStem = "某某某标签丙焕瓶与明火的距离不得小于十米"

    private fun snap(stem: String, opts: List<String>) = ScreenSnapshot(
        stem = stem,
        type = QuestionType.SINGLE,
        options = opts.mapIndexed { i, t -> ScreenOption(i, t) },
        hasNextButton = true,
        isSubmitScreen = false
    )

    @Test
    fun `题干全灭但屏幕选项唯一反查-救援点击`() {
        DefenseCounters.reset()
        val decider = MatchDecider(QuestionMatcher(listOf(q1, q2)))
        // 前置确认：匹配器确实返回 null（否则测不到救援通道）
        assertEquals(null, QuestionMatcher(listOf(q1, q2)).match(dirtyStem, QuestionType.SINGLE))
        val d = decider.decide(snap(dirtyStem, listOf("8米", "10米", "15米")))
        assertTrue("应经反查救援产出点击，实际=$d", d is FlowDecision.Click)
        assertEquals(listOf(1), (d as FlowDecision.Click).indices)
        assertEquals(1, DefenseCounters.rescueZeroHit.get())
        DefenseCounters.reset()
    }

    @Test
    fun `多解时放弃救援维持Skip`() {
        DefenseCounters.reset()
        val q3 = Question(
            QuestionType.SINGLE, "乙炔瓶与明火的距离一般不得小于10米储存时应保持通风",
            listOf(BankOption('A', "8米"), BankOption('B', "10米"), BankOption('C', "15米")),
            "A", listOf("8米")
        )
        val decider = MatchDecider(QuestionMatcher(listOf(q1, q2, q3)))
        val d = decider.decide(snap(dirtyStem, listOf("8米", "10米", "15米")))
        assertTrue("两解无法确定 → 必须 Skip，实际=$d", d is FlowDecision.Skip)
        assertEquals(0, DefenseCounters.rescueZeroHit.get())
        DefenseCounters.reset()
    }

    @Test
    fun `题干毫无交集的纯选项巧合不救援`() {
        DefenseCounters.reset()
        val decider = MatchDecider(QuestionMatcher(listOf(q1, q2)))
        val d = decider.decide(snap("今天天气适合户外锻炼注意防晒补水", listOf("8米", "10米", "15米")))
        assertTrue("相似度 <0.45 → Skip，实际=$d", d is FlowDecision.Skip)
        assertEquals(0, DefenseCounters.rescueZeroHit.get())
        DefenseCounters.reset()
    }
}
