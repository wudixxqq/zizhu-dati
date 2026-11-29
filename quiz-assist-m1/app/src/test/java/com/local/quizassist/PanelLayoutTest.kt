package com.local.quizassist

import com.local.quizassist.engine.PanelLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 悬浮窗内部布局自适应回归（2026-11-29）。
 *
 * 场景：悬浮窗改为可拖拽调整尺寸（显式像素宽高）后，
 * 内部元素必须跟着尺寸走 —— 变窄自动换行不溢出、变高展示更多统计行、
 * 提示区优先保留（答案不截断）、按钮列永远完整可见。
 */
class PanelLayoutTest {

    // 典型参数（1080x2400 设备，density=3）
    private val paddingH = 20   // 左右内边距合计
    private val paddingV = 42   // 上下内边距合计（含底部抓手留白）
    private val buttonsWidth = 222  // 按钮列 74dp
    private val gap = 30        // 列间距 10dp
    private val lineHeight = 45 // 统计行高 11sp ≈ 15dp
    private val statusHeight = 54   // 状态行 13sp ≈ 18dp
    private val statsMargin = 12    // 统计区上间距 4dp
    private val minLines = 3
    private val maxLines = 12

    @Test
    fun `左列可用宽度随窗口宽度线性变化`() {
        val avail = PanelLayout.infoAvailableWidth(
            windowWidth = 900,
            paddingLeft = 30, paddingRight = 30,
            buttonsWidth = buttonsWidth, gap = gap,
            minInfoWidth = 120
        )
        // 900 - 30 - 30 - 222 - 30 = 588
        assertEquals(588, avail)
    }

    @Test
    fun `窗口变宽时左列可用宽度同步变大`() {
        fun avail(w: Int) = PanelLayout.infoAvailableWidth(
            w, 30, 30, buttonsWidth, gap, 120
        )
        assertTrue("变宽后可用宽度必须更大", avail(1200) > avail(600))
    }

    @Test
    fun `窗口被拖得很窄时左列仍保留最小可视宽度`() {
        val avail = PanelLayout.infoAvailableWidth(
            windowWidth = 200,   // 远小于按钮列+内边距之和
            paddingLeft = 30, paddingRight = 30,
            buttonsWidth = buttonsWidth, gap = gap,
            minInfoWidth = 120
        )
        assertEquals(120, avail)
    }

    @Test
    fun `窗口变高时统计行数增加`() {
        fun lines(innerH: Int) = PanelLayout.statsLines(
            innerHeight = innerH, statusHeight = statusHeight, statsMargin = statsMargin,
            alertHeight = 0, lineHeight = lineHeight, minLines = minLines, maxLines = maxLines
        )
        assertEquals(minLines, lines(200))
        assertTrue("变高后行数必须更多", lines(600) > lines(200))
    }

    @Test
    fun `统计行数不超过上限`() {
        val lines = PanelLayout.statsLines(
            innerHeight = 5000, statusHeight = statusHeight, statsMargin = statsMargin,
            alertHeight = 0, lineHeight = lineHeight, minLines = minLines, maxLines = maxLines
        )
        assertEquals(maxLines, lines)
    }

    @Test
    fun `提示区可见时统计行数让位保证答案完整可读`() {
        // 无提示区时统计区可用 8 行
        val withoutAlert = PanelLayout.statsLines(
            innerHeight = 600, statusHeight = statusHeight, statsMargin = statsMargin,
            alertHeight = 0, lineHeight = lineHeight, minLines = minLines, maxLines = maxLines
        )
        // 提示区吃掉 300px 后统计区必须让出空间
        val withAlert = PanelLayout.statsLines(
            innerHeight = 600, statusHeight = statusHeight, statsMargin = statsMargin,
            alertHeight = 300, lineHeight = lineHeight, minLines = minLines, maxLines = maxLines
        )
        assertTrue("提示区出现后统计行数必须减少", withAlert < withoutAlert)
        assertTrue("统计区至少保留最小行数", withAlert >= minLines)
    }

    @Test
    fun `高度极小时统计行数不低于下限且提示区仍保留空间`() {
        val lines = PanelLayout.statsLines(
            innerHeight = 120, statusHeight = statusHeight, statsMargin = statsMargin,
            alertHeight = 400, lineHeight = lineHeight, minLines = minLines, maxLines = maxLines
        )
        assertEquals(minLines, lines)
    }

    @Test
    fun `行高非法时退回最小行数不抛异常`() {
        val lines = PanelLayout.statsLines(
            innerHeight = 600, statusHeight = statusHeight, statsMargin = statsMargin,
            alertHeight = 0, lineHeight = 0, minLines = minLines, maxLines = maxLines
        )
        assertEquals(minLines, lines)
    }

    @Test
    fun `内容自然宽度由文本列加按钮列组成`() {
        val width = PanelLayout.naturalWidth(
            infoWidth = 500, buttonsWidth = buttonsWidth, gap = gap,
            paddingLeft = 30, paddingRight = 30
        )
        // 30 + 500 + 30 + 222 + 30 = 812
        assertEquals(812, width)
    }

    @Test
    fun `内容自然高度取文本列与按钮列的较高者`() {
        // 按钮列更高（4 个按钮）→ 以按钮列为准，按钮永不被截断
        val h = PanelLayout.naturalHeight(
            infoHeight = 120, buttonsHeight = 300,
            paddingTop = 30, paddingBottom = 42
        )
        assertEquals(372, h)
        // 文本列更高 → 以文本列为准
        val h2 = PanelLayout.naturalHeight(
            infoHeight = 500, buttonsHeight = 300,
            paddingTop = 30, paddingBottom = 42
        )
        assertEquals(572, h2)
    }
}
