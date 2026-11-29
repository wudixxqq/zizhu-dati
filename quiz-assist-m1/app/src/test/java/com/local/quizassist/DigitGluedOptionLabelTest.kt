package com.local.quizassist

import com.local.quizassist.core.matcher.QuestionMatcher
import com.local.quizassist.core.model.BankOption
import com.local.quizassist.core.model.Question
import com.local.quizassist.core.model.QuestionType
import com.local.quizassist.engine.MatchDecider
import com.local.quizassist.engine.OcrScreenParser
import com.local.quizassist.engine.model.FlowDecision
import com.local.quizassist.engine.model.Point
import com.local.quizassist.engine.model.ScreenOption
import com.local.quizassist.engine.model.ScreenSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 复选框误读成数字粘在选项标签前（真机 q46，2026-11-28 14:44）。
 *
 * 场景帧实锤：PP-OCR 把 A 行方框读成「7」→「7A. 观光列车的牵引连接装置及其二次保护」，
 * 既有混淆集 [0OoQq] 不覆盖任意数字 → 该行不命中任何选项规则被当噪声丢弃 →
 * 屏幕 5 选项只解析出 4 个（A 丢失）→「屏幕未找到答案文字」误暂停（文字明明在屏上）。
 *
 * 修复：新增「单个数字+字母+分隔符必须有」规则（optionDigitLabel / optionDigitPrefixOnly），
 * 「1A栋建筑」这类无分隔符正文不受影响。
 */
class DigitGluedOptionLabelTest {

    private fun line(t: String, x: Int, y: Int) = OcrScreenParser.OcrLine(t, Point(x, y))

    /** 真机 14:44 场景帧关键行（悬浮窗区域行运行时已剔除，此处省略） */
    private val q46SceneLines = listOf(
        line("多选题", 104, 623),
        line("46.场(厂)内专用机动车辆有下列哪些情形之一", 543, 685),
        line("仍继续使用的，应判定为重大事故隐患？", 460, 742),
        line("7A. 观光列车的牵引连接装置及其二次保护", 579, 826),
        line("装置缺失或失效", 216, 924),
        line("B. 非公路用旅游观光车辆超过最大行驶坡", 596, 1023),
        line("度使用", 117, 1123),
        line("C. 定期检验的检验结论为“不合格", 516, 1221),
        line("D. 制动(包括行车、驻车)装置缺失或失效", 596, 1319),
        line("E. 电动车辆电源紧急切断装置缺失或失效", 598, 1419),
        line("上一题", 295, 1678),
        line("提交试卷", 545, 1677),
        line("下一题", 808, 1676)
    )

    @Test
    fun `真机q46场景帧-5选项完整解析且A行文字含续行`() {
        val snap = OcrScreenParser.parse(q46SceneLines)!!
        println("选项 = ${snap.options.map { it.label to it.text }}")
        assertEquals("修复前 4 个（A 丢失），应为 5 个", 5, snap.options.size)
        assertEquals("A", snap.options[0].label)
        assertTrue(
            "A 选项应含折行续文合并",
            snap.options[0].text.startsWith("观光列车的牵引连接装置及其二次保护") &&
                snap.options[0].text.contains("装置缺失或失效")
        )
        assertTrue("题干不受粘连行影响", snap.stem.startsWith("46."))
    }

    @Test
    fun `粘连数字字母块独立行保留空槽位`() {
        // 「7A.」独占一行（正文被整段漏掉）→ 集合补全所需的空槽位
        val snap = OcrScreenParser.parse(
            listOf(
                line("12.某仓库的火灾危险性类别为（）。", 500, 700),
                line("7A.", 120, 800),
                line("B. 乙类", 150, 900),
                line("C. 丙类", 150, 1000)
            )
        )!!
        assertEquals(3, snap.options.size)
        assertEquals("A", snap.options[0].label)
        assertEquals("", snap.options[0].text)
    }

    @Test
    fun `无分隔符的数字字母正文不误判为选项`() {
        val snap = OcrScreenParser.parse(
            listOf(
                line("17.下列建筑中，属于1A栋建筑高度大于24m的有（）。", 500, 700),
                line("A. 住宅建筑", 150, 800),
                line("B. 办公楼", 150, 900),
                line("下一题", 808, 1200),
                line("上一题", 300, 1200)
            )
        )!!
        assertEquals("「1A栋」粘连文本不得拆成选项", 2, snap.options.size)
        assertEquals(listOf("住宅建筑", "办公楼"), snap.options.map { it.text })
    }

    @Test
    fun `端到端-q46产出点击ABCD对应下标而非暂停`() {
        val bank = listOf(
            Question(
                QuestionType.MULTIPLE,
                "场(厂)内专用机动车辆有下列哪些情形之一仍继续使用的,应判定为重大事故隐患?",
                listOf(
                    BankOption('A', "观光列车的牵引连接装置及其二次保护装置缺失或失效"),
                    BankOption('B', "非公路用旅游观光车辆超过最大行驶坡度使用"),
                    BankOption('C', "定期检验的检验结论为“不合格”"),
                    BankOption('D', "制动(包括行车、驻车)装置缺失或失效"),
                    BankOption('E', "电动车辆电源紧急切断装置缺失或失效")
                ),
                "ACDE",
                listOf(
                    "观光列车的牵引连接装置及其二次保护装置缺失或失效",
                    "定期检验的检验结论为“不合格”",
                    "制动(包括行车、驻车)装置缺失或失效",
                    "电动车辆电源紧急切断装置缺失或失效"
                )
            )
        )
        val snap = ScreenSnapshot(
            stem = "46.场(厂)内专用机动车辆有下列哪些情形之一仍继续使用的，应判定为重大事故隐患？",
            type = QuestionType.MULTIPLE,
            options = listOf(
                ScreenOption(0, "观光列车的牵引连接装置及其二次保护装置缺失或失效", "A"),
                ScreenOption(1, "非公路用旅游观光车辆超过最大行驶坡度使用", "B"),
                ScreenOption(2, "定期检验的检验结论为“不合格", "C"),
                ScreenOption(3, "制动(包括行车、驻车)装置缺失或失效", "D"),
                ScreenOption(4, "电动车辆电源紧急切断装置缺失或失效", "E")
            ),
            hasNextButton = true,
            isSubmitScreen = false
        )
        val d = MatchDecider(QuestionMatcher(bank)).decide(snap)
        println("q46 端到端决策 = $d")
        assertTrue("应产出点击（修复前为『屏幕未找到答案文字』PAUSE），实际=$d", d is FlowDecision.Click)
        assertEquals(listOf(0, 2, 3, 4), (d as FlowDecision.Click).indices)
    }
}
