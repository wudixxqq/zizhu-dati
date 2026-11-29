package com.local.quizassist

import com.local.quizassist.engine.FlowPolicy
import com.local.quizassist.engine.SelectionDetector.State
import com.local.quizassist.engine.model.Point
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 同行重复框错位证据过滤（真机 q31，2026-11-28 12:32）。
 *
 * 场景：ROI 二次识别把 B 行读成标签框「RB」(176,1095) + 正文框「二」(201,1096) 两个选项，
 * 点「二」正确选中 B 后，「RB」扫描带读到同一个蓝点 → 旧实现误报
 * 「点击错位：非目标选项被选中(idx=0)」。截图实锤屏幕仅 B 选中且正是目标。
 */
class SameRowDedupeTest {

    private val S = State.SELECTED
    private val U = State.UNSELECTED

    @Test
    fun `q31场景-同行标签框与正文框重复不误报错位`() {
        val centers = listOf(Point(176, 1095), Point(201, 1096), Point(201, 1190))
        val states = listOf(S, S, U) // RB 与 二 读到同一个蓝点
        assertEquals(
            "同一物理行的重复框不构成错位证据", emptyList<Int>(),
            FlowPolicy.wrongSelectionEvidence(states, listOf(1), centers)
        )
    }

    @Test
    fun `真错位-相邻行被点亮仍必须报告`() {
        // MIUI 小窗特征：点 B(1096) 亮了上一行 A(1000)，行距 96 > 55 → 不得豁免
        val centers = listOf(Point(176, 1000), Point(201, 1096), Point(201, 1190))
        val states = listOf(S, U, U)
        assertEquals(listOf(0), FlowPolicy.wrongSelectionEvidence(states, listOf(1), centers))
    }

    @Test
    fun `q90导航幻影行距250px不受豁免`() {
        // 幻影选项在导航行 y=1791，目标在 940..1533 → 错位证据保留（保守暂停语义不变）
        val centers = listOf(
            Point(586, 940), Point(600, 1137), Point(594, 1335), Point(575, 1533),
            Point(330, 1791)
        )
        val states = listOf(U, U, U, U, S)
        assertEquals(listOf(4), FlowPolicy.wrongSelectionEvidence(states, listOf(0, 1, 2, 3), centers))
    }

    @Test
    fun `坐标缺失时保守保留证据`() {
        val centers = listOf(null, Point(201, 1096))
        val states = listOf(S, S)
        assertEquals(listOf(0), FlowPolicy.wrongSelectionEvidence(states, listOf(1), centers))
    }

    @Test
    fun `未选中与目标自身不计入`() {
        val centers = listOf(Point(176, 1095), Point(201, 1096))
        assertEquals(emptyList<Int>(), FlowPolicy.wrongSelectionEvidence(listOf(U, S), listOf(1), centers))
    }

    @Test
    fun `行距阈值语义`() {
        // 重复框 dy≤45（实测）< 55 < 真实行距 ≈100
        assertTrue(FlowPolicy.SAME_ROW_DY_PX >= 46)
        assertTrue(FlowPolicy.SAME_ROW_DY_PX <= 70)
    }

    // ===== 真机 2026-11-29 13:56 扩展：ROI 重复行在解析层就去重 + 单选题点前放宽 =====

    private fun line(text: String, x: Int, y: Int) =
        com.local.quizassist.engine.OcrScreenParser.OcrLine(text, Point(x, y))

    @Test
    fun `解析器-ROI重复行合并为单选项`() {
        // 日志实录「选项=7:[8, 8, 10, 10]」：ROI 补识别把已读出的行再补一条（y 偏移 ≤55）
        val snap = com.local.quizassist.engine.OcrScreenParser.parse(
            listOf(
                line("13.心脏骤停发生后，对患者复苏的黄金时间为(）分钟。", 400, 700),
                line("A.8", 200, 900), line("B.10", 200, 1000),
                line("C.5", 200, 1100), line("D.4", 200, 1200),
                line("A.8", 210, 930), line("B.10", 210, 1030)
            )
        )!!
        assertEquals("同行重复行应去重", 4, snap.options.size)
        assertEquals(listOf("8", "10", "5", "4"), snap.options.map { it.text })
        assertEquals("下标必须连续重排", listOf(0, 1, 2, 3), snap.options.map { it.index })
    }

    @Test
    fun `解析器-相邻行同文不误删`() {
        // 真实题库存在相邻选项同文（行距 ≈100 > 55），不得当成重复框删掉
        val snap = com.local.quizassist.engine.OcrScreenParser.parse(
            listOf(
                line("13.测试题干内容一二三", 400, 700),
                line("A.8", 200, 900), line("B.8", 200, 1000), line("C.10", 200, 1100)
            )
        )!!
        assertEquals(3, snap.options.size)
    }

    @Test
    fun `单选题点前非目标已选中不暂停多选判断仍暂停`() {
        // 单选：点击目标会替换旧选中（点后校验兜底错位）→ 不暂停
        org.junit.Assert.assertFalse(
            FlowPolicy.preClickWrongSelectionPauses(com.local.quizassist.core.model.QuestionType.SINGLE, false)
        )
        // 多选/判断：点击目标不会取消其他选中 → 维持暂停
        org.junit.Assert.assertTrue(
            FlowPolicy.preClickWrongSelectionPauses(com.local.quizassist.core.model.QuestionType.MULTIPLE, false)
        )
        org.junit.Assert.assertTrue(
            FlowPolicy.preClickWrongSelectionPauses(com.local.quizassist.core.model.QuestionType.JUDGE, false)
        )
        // 目标已选中 + 非目标也选中：再点目标会取消选中，任何题型都暂停
        org.junit.Assert.assertTrue(
            FlowPolicy.preClickWrongSelectionPauses(com.local.quizassist.core.model.QuestionType.SINGLE, true)
        )
    }
}
