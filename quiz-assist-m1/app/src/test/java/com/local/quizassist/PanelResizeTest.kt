package com.local.quizassist

import com.local.quizassist.engine.PanelResize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 悬浮窗尺寸调整回归（2026-11-29）。
 *
 * 覆盖：宽高同步实时调整、最小/最大尺寸钳制、屏幕内回移、内容高度底线。
 */
class PanelResizeTest {

    private val screenW = 1080
    private val screenH = 1920
    private val margin = 24
    private val minW = 200
    private val minH = 190
    private val maxW = screenW - margin * 2
    private val maxH = screenH - margin * 2

    private fun resize(
        x: Int = 100,
        y: Int = 200,
        w: Int = 400,
        h: Int = 300,
        dx: Int = 0,
        dy: Int = 0
    ) = PanelResize.resize(
        x, y, w, h, dx, dy,
        minW, minH, maxW, maxH,
        screenW, screenH, margin
    )

    @Test
    fun `拖拽右下角时宽高同步等量放大`() {
        val r = resize(dx = 60, dy = 40)
        assertEquals(460, r.width)
        assertEquals(340, r.height)
        // 左上角锚定：位置不变，右下角跟手
        assertEquals(100, r.x)
        assertEquals(200, r.y)
    }

    @Test
    fun `向左上拖拽时宽高同步等量缩小`() {
        val r = resize(dx = -60, dy = -40)
        assertEquals(340, r.width)
        assertEquals(260, r.height)
        assertEquals(100, r.x)
        assertEquals(200, r.y)
    }

    @Test
    fun `不会缩到小于最小尺寸`() {
        val r = resize(dx = -9999, dy = -9999)
        assertEquals(minW, r.width)
        assertEquals(minH, r.height)
    }

    @Test
    fun `不会放大超过屏幕可用范围`() {
        val r = resize(dx = 99999, dy = 99999)
        assertEquals(maxW, r.width)
        assertEquals(maxH, r.height)
    }

    @Test
    fun `触到屏幕右边缘时整体左移保持可见`() {
        // 面板左边已贴近右边，再向右拖 → 宽度被钳制，同时左边回移，面板不越界
        val r = resize(x = 600, w = 400, dx = 200)
        assertTrue("右边不得越界", r.x + r.width <= screenW - margin)
        assertTrue("左边不得越界", r.x >= 0)
        assertTrue("宽度应被钳制在屏幕内", r.width <= maxW)
    }

    @Test
    fun `触到屏幕下边缘时整体上移保持可见`() {
        val r = resize(y = 1500, h = 300, dy = 500)
        assertTrue("下边不得越界", r.y + r.height <= screenH - margin)
        assertTrue("上边不得越界", r.y >= 0)
    }

    @Test
    fun `内容更高时窗口自动增高到内容高度`() {
        // 用户想要 300px，但内容需要 500px → 实际高度取 500（内容不被裁剪）
        val h = PanelResize.effectiveHeight(
            userHeight = 300, contentHeight = 500, minHeight = minH, maxHeight = maxH
        )
        assertEquals(500, h)
    }

    @Test
    fun `内容更矮时保留用户设定的高度`() {
        // 用户放大到 800px，内容只要 200px → 保留用户尺寸（用户可自由放大面板）
        val h = PanelResize.effectiveHeight(
            userHeight = 800, contentHeight = 200, minHeight = minH, maxHeight = maxH
        )
        assertEquals(800, h)
    }

    @Test
    fun `高度始终不小于最小高度`() {
        val h = PanelResize.effectiveHeight(
            userHeight = 10, contentHeight = 10, minHeight = minH, maxHeight = maxH
        )
        assertEquals(minH, h)
    }

    @Test
    fun `高度不超过屏幕可用高度`() {
        val h = PanelResize.effectiveHeight(
            userHeight = 99999, contentHeight = 99999, minHeight = minH, maxHeight = maxH
        )
        assertEquals(maxH, h)
    }

    @Test
    fun `尺寸钳制在非法区间时取下限不抛异常`() {
        assertEquals(50, PanelResize.clampSize(10, 50, 20))
        assertEquals(50, PanelResize.clampSize(100, 50, 20))
        // 正常区间 → 钳制到边界内
        assertEquals(20, PanelResize.clampSize(10, 20, 50))
        assertEquals(50, PanelResize.clampSize(100, 20, 50))
    }

    @Test
    fun `最小尺寸常量保证按钮列与状态行可见`() {
        // 按钮列 74dp + 间距 10dp + 内边距 20dp + 文本列最小可视宽 → 最小宽度需 ≥ 200dp
        assertTrue("最小宽度不足以放下按钮列", PanelResize.MIN_WIDTH_DP >= 200f)
        // 按钮列 4×34dp + 间距 + 抓手留白 32dp + 内边距 → 最小高度需 ≥ 190dp
        assertTrue("最小高度不足以放下按钮列", PanelResize.MIN_HEIGHT_DP >= 190f)
    }
}
