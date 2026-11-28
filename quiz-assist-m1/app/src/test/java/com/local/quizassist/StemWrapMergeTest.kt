package com.local.quizassist

import com.local.quizassist.core.matcher.QuestionMatcher
import com.local.quizassist.core.model.BankOption
import com.local.quizassist.core.model.Question
import com.local.quizassist.core.model.QuestionType
import com.local.quizassist.engine.MatchDecider
import com.local.quizassist.engine.OcrScreenParser
import com.local.quizassist.engine.StemPostProcessor
import com.local.quizassist.engine.model.FlowDecision
import com.local.quizassist.engine.model.Point
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 方案B 回归（docs/ambiguous-hit5-investigation.md）：题干「句中换行」续行合并。
 *
 * 真机 q48 帧：题干折两行，前行以「应」结尾——旧占位符规则不合并导致题干截断，
 * 放大同模板家族歧义。合并后应走 exact 通道 1.00 直接命中，不再进入消歧分支。
 */
class StemWrapMergeTest {

    private fun line(t: String, x: Int, y: Int) = OcrScreenParser.OcrLine(t, Point(x, y))

    private fun multi(stem: String, vararg answers: String) = Question(
        QuestionType.MULTIPLE, stem,
        answers.mapIndexed { i, a -> BankOption('A' + i, a) },
        (0 until answers.size).joinToString("") { ('A' + it).toString() },
        answers.toList()
    )

    /** 真机题库同模板家族（与 AmbiguityResolveTest 同源，取关键 3 员即可复现歧义） */
    private val famBank = listOf(
        multi("锅炉有下列哪些情形之一仍继续使用的,应判定为重大事故隐患？",
            "定期检验的检验结论为“不符合要求”", "热工仪表失效或控制电(气)源中断,导致无法监视、调整主要运行参数",
            "安全阀(爆破片装置)缺失或失效"),
        multi("电梯有下列哪些情形之一仍继续使用的,应判定为重大事故隐患？",
            "定期检验的检验结论为“不合格”", "乘客与载货电梯门锁安全回路被短接", "限速器-安全钳联动试验失效"),
        multi("场(厂)内专用机动车辆有下列哪些情形之一仍继续使用的,应判定为重大事故隐患？",
            "定期检验的检验结论为“不合格”", "电动车辆电源紧急切断装置缺失或失效",
            "制动(包括行车、驻车)装置缺失或失效")
    )

    /** q48 异常帧的 OCR 行（坐标取自真机探针实测） */
    private val q48Lines = listOf(
        line("在线练习", 538, 161),
        line("单选题", 104, 623),
        line("48.电梯有下列哪些情形之一仍继续使用的，应", 534, 685),
        line("判定为重大事故隐患？", 280, 742),
        line("A. 定期检验的检验结论为“不合格", 510, 826),
        line("B. 乘客与载货电梯门锁安全回路被短接", 576, 924),
        line("C. 限速器-安全钳联动试验失效", 488, 1022),
        line("上一题", 330, 1281),
        line("提交试卷", 546, 1280),
        line("下一题", 808, 1281)
    )

    @Test
    fun `q48两行题干-合并后exact命中不再歧义`() {
        val snap = OcrScreenParser.parse(q48Lines)
        assertTrue("应解析出快照", snap != null)
        assertEquals("题干应合并完整",
            "48.电梯有下列哪些情形之一仍继续使用的，应判定为重大事故隐患？", snap!!.stem)

        val matcher = QuestionMatcher(famBank)
        val m = matcher.match(snap.stem)
        assertTrue("应命中", m != null)
        assertTrue("应走精确通道", m!!.byExact)
        assertEquals(1.0, m.score, 1e-9)
        assertFalse("完整题干不应判歧义", m.ambiguous)

        val d = MatchDecider(matcher).decide(snap)
        assertTrue("应直接点击，实际=$d", d is FlowDecision.Click)
        assertEquals(listOf(0, 1, 2), (d as FlowDecision.Click).indices)
    }

    @Test
    fun `长题干四行链式合并`() {
        // q7 帧形态：题干折 4 行，行距 ~57px
        val lines = listOf(
            line("7.固体硝酸铵仓库周边（）m内存放易燃易爆", 535, 686),
            line("物品或建有涉及易燃易爆物品的生产装置或储", 532, 742),
            line("存设施，属于《化工和危险化学品生产经营企", 532, 800),
            line("业重大生产安全事故隐患判定准则》中规定的", 531, 857),
            line("重大事故隐患判定情形", 288, 914)
        )
        val merged = StemPostProcessor.mergeWrapped(lines.map { it.text to it.center })
        assertEquals("5 行应并为 1 段", 1, merged.size)
        assertEquals(
            "7.固体硝酸铵仓库周边（）m内存放易燃易爆物品或建有涉及易燃易爆物品的生产装置或储存设施，属于《化工和危险化学品生产经营企业重大生产安全事故隐患判定准则》中规定的重大事故隐患判定情形",
            merged[0].first
        )
    }

    @Test
    fun `防误并-行距过大不合并`() {
        val merged = StemPostProcessor.mergeWrapped(listOf(
            Pair("1.设备检查的主要内容包括", Point(100, 300)),
            Pair("独立的一行说明文字", Point(100, 700))   // gap=400 > 160
        ))
        assertEquals(2, merged.size)
    }

    @Test
    fun `防误并-前行句末标点不合并`() {
        val merged = StemPostProcessor.mergeWrapped(listOf(
            Pair("2.该说法是正确的。", Point(100, 300)),
            Pair("下一段开头文字", Point(100, 350))
        ))
        assertEquals(2, merged.size)
    }

    @Test
    fun `防误并-选项字母与题号行不并入题干`() {
        val merged = StemPostProcessor.mergeWrapped(listOf(
            Pair("3.心肺复苏按压频率为", Point(100, 300)),
            Pair("B.60-80次", Point(100, 350)),          // 选项前缀
            Pair("4.第二题题干", Point(100, 400))          // 新题号
        ))
        assertEquals("带前缀的行不应被合并", 3, merged.size)
    }

    @Test
    fun `P3-四字尾行并入-三字状态词仍挡住`() {
        // 真机 q87 帧尾行「判定情形」(4字) 必须并入；面板状态词「已暂停」(3字) 不得并入
        val merged = StemPostProcessor.mergeWrapped(listOf(
            Pair("87.液氨充装未使用万向管道充装系统，属于《化工和危险化学品", Point(522, 685)),
            Pair("生产经营企业重大生产安全事故隐患判定准则》中规定的重大事故隐患", Point(531, 742)),
            Pair("判定情形", Point(143, 799))
        ))
        assertEquals(1, merged.size)
        assertTrue(merged[0].first.endsWith("判定情形"))

        val blocked = StemPostProcessor.mergeWrapped(listOf(
            Pair("87.某题干未完结的文字", Point(100, 685)),
            Pair("已暂停", Point(100, 740))   // 3 字状态词
        ))
        assertEquals(2, blocked.size)
    }

    @Test
    fun `占位符断行旧规则保持有效`() {
        val merged = StemPostProcessor.mergeWrapped(listOf(
            Pair("1.在心肺复苏急救中推荐的每次吹气时间为[", Point(100, 300)),
            Pair("] 。 ( )", Point(60, 357))
        ))
        assertEquals(1, merged.size)
        assertTrue(merged[0].first.endsWith("] 。 ( )"))
    }
}
