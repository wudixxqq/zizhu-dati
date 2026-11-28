package com.local.quizassist

import com.local.quizassist.core.TextNormalizer
import com.local.quizassist.core.matcher.QuestionMatcher
import com.local.quizassist.data.import.QuestionBankParser
import com.local.quizassist.data.xlsx.MiniXlsxReader
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 用真实题库 + 当前匹配器，回归真机日志里出现过的全部「未收录/歧义」题干，
 * 统计还有多少漏判（离线验证，不占用设备）。
 */
class HistoricalSkipRegressionTest {

    /** 真机日志里出现过的 SKIP/PAUSE 题干（OCR 实读） */
    private val historical = listOf(
        "3.特种设备月调度:由单位()每月至少听取",
        "2.判断意识、呼吸、脉搏,以确定患者心跳呼",
        "5.在心肺复苏过程中,应尽量减少中断胸外按",
        "7.使便用各类特种设设备(不含气瓶)总量()台",
        "8.《化工和危险化学品生产经营企业重大生产",
        "12.心脏骤停发生后,",
        "16.按最新国际心肺复苏指南要求,胸外心脏按",
        "18.心肺复苏中单或双人复苏时胸外按压与通气",
        "24.《化工和危险化学品生产经营企业重大生产",
        "25.便用各类特种设备(不含气瓶)总量()",
        "30.异常工況现场处置时,同一装置区內超过0人或无美人员进入",
        "8.下列哪那顶不是心肺复苏成功的指标[]。()",
        "6.心肺复苏中单或双人复苏时胸外接压与通气",
        "9.下列哪顶不是心肺复苏成功的指标1。()",
        "3.《化工和危险化学品生产经营企业重大生产",
        "19.下列哪项不是心肺复苏成功的指标[1。(VPN"
    )

    @Test
    fun `历史未收录题干的匹配回归`() {
        val file = System.getProperty("quiz.bank")?.let { File(it) }?.takeIf { it.exists() }
        assumeTrue("题库不存在，跳过", file != null)
        val questions = MiniXlsxReader().read(file!!)
            .flatMap { QuestionBankParser.parse(it.name, it.rows).questions }
            .distinctBy { TextNormalizer.normalize(it.stem) }
        val matcher = QuestionMatcher(questions)

        var hit = 0; var ambiguous = 0; var miss = 0
        for (stem in historical) {
            val r = matcher.match(stem)
            val state = when {
                r == null -> { miss++; "❌ 仍未收录" }
                r.ambiguous -> { ambiguous++; "⚠️ 歧义(可由屏幕选项消解)" }
                else -> { hit++; "✅ 命中「${r.question.stem.take(18)}」答案=${r.question.answerTexts}" }
            }
            println("  ${state.padEnd(40)} ← $stem")
        }
        println("合计：命中 $hit / 歧义 $ambiguous / 仍未收录 $miss（共 ${historical.size}）")
        assertEquals("仍有题目完全匹配不上", 0, miss)
    }
}
