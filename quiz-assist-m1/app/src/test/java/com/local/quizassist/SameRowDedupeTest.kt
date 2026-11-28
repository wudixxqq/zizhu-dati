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
}
