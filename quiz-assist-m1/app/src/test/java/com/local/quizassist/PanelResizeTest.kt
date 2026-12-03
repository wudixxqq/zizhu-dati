package com.local.quizassist

import com.local.quizassist.engine.PanelResize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 悬浮窗尺寸调整回归（2026-12-02 顶部行改版：单档下限，按钮行永不换行）。
 *
 * 覆盖：宽高同步实时调整、单档最小尺寸钳制（300×150dp）、
 * 无跳变、屏幕内回移、内容高度底线、默认尺寸规范。
 */
class PanelResizeTest {

    private val screenW = 1080
    private val screenH = 1920
    private val margin = 24
    private val minW = 300
    private val minH = 150
    private val maxW = screenW - margin * 2
    private val maxH = screenH - margin * 2

    private fun resize(
        x: Int = 100,
        y: Int = 200,
        w: Int = 600,
        h: Int = 300,
        dx: Int = 0,
        dy: Int = 0
    ) = PanelResize.resize(
        x, y, w, h, dx, dy,
        minW, minH,
        maxW, maxH,
        screenW, screenH, margin
    )

    @Test
    fun `拖拽右下角时宽高同步等量放大`() {
        val r = resize(dx = 60, dy = 40)
        assertEquals(660, r.width)
        assertEquals(340, r.height)
        // 左上角锚定：位置不变，右下角跟手
        assertEquals(100, r.x)
        assertEquals(200, r.y)
    }

    @Test
    fun `向左上拖拽时宽高同步等量缩小`() {
        val r = resize(dx = -60, dy = -40)
        assertEquals(540, r.width)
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
    fun `只拖宽度也停在结构下限`() {
        // 按钮行不换行 → 宽度下限即硬下限，与高度是否拖动无关
        val narrow = resize(dx = -9999)
        assertEquals(minW, narrow.width)
        assertEquals(300, narrow.height)
        val low = resize(dy = -9999)
        assertEquals(600, low.width)
        assertEquals(minH, low.height)
    }

    @Test
    fun `连续缩小只停不跳`() {
        var w = 600
        var h = 300
        var maxJump = 0
        repeat(80) {
            val r = resize(w = w, h = h, dx = -10, dy = -10)
            maxJump = maxOf(maxJump, kotlin.math.abs(r.width - w), kotlin.math.abs(r.height - h))
            w = r.width
            h = r.height
        }
        assertEquals(minW, w)
        assertEquals(minH, h)
        assertTrue("出现尺寸跳变 maxJump=$maxJump", maxJump <= 12)
    }

    @Test
    fun `不会放大超过屏幕可用范围`() {
        val r = resize(dx = 99999, dy = 99999)
        assertEquals(maxW, r.width)
        assertEquals(maxH, r.height)
    }

    @Test
    fun `触到屏幕右边缘时整体左移保持可见`() {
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
        val h = PanelResize.effectiveHeight(
            userHeight = 300, contentHeight = 500, minHeight = minH, maxHeight = maxH
        )
        assertEquals(500, h)
    }

    @Test
    fun `内容更矮时保留用户设定的高度`() {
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
        assertEquals(20, PanelResize.clampSize(10, 20, 50))
        assertEquals(50, PanelResize.clampSize(100, 20, 50))
    }

    @Test
    fun `默认尺寸贴顶且横向占满最大可用`() {
        val r = PanelResize.defaultSize(1080, 1920, 400, 24, 150)
        assertEquals(0, r.y)                                   // Y 轴起点，无间隙
        assertEquals(24, r.x)                                  // 左边缘距
        assertEquals(1080 - 24 * 2, r.width)                   // 横向最大可用
        assertEquals(400, r.height)                            // 纵向固定 400px
    }

    @Test
    fun `默认高度低于下限时抬升到下限`() {
        // 超高密度屏：400px < minHeightPx → 高度钳到内容下限，避免顶部行+统计区被裁
        val r = PanelResize.defaultSize(1080, 1920, 400, 24, 460)
        assertEquals(460, r.height)
    }

    @Test
    fun `默认尺寸在任意分辨率都不越界`() {
        val cases = listOf(
            Triple(720, 1280, 400),
            Triple(1440, 2560, 400),
            Triple(1080, 1920, 400),
            Triple(480, 800, 400),
            Triple(360, 640, 900)     // 固定高超过屏高 → 钳到屏内
        )
        for ((sw, sh, fixedH) in cases) {
            val r = PanelResize.defaultSize(sw, sh, fixedH, 24, 150)
            assertEquals("y 必须贴顶", 0, r.y)
            assertTrue("宽 $sw 下右缘越界 right=${r.x + r.width}", r.x + r.width <= sw)
            assertTrue("高 $sh 下下缘越界 bottom=${r.y + r.height}", r.y + r.height <= sh)
            assertTrue("尺寸非法 w=${r.width} h=${r.height}", r.width > 0 && r.height > 0)
        }
    }

    @Test
    fun `最小尺寸常量的数学依据`() {
        // 宽下限：状态文字保底 48 + 间距 6 + 按钮行 226（40×4+54+3×4）+ 内边距 20 = 300dp
        // 铁律：任何合法宽度下按钮行完整放下且状态文字可见（真机教训 2026-11-29：info 宽 0 文字消失）
        assertTrue(PanelResize.MIN_WIDTH_DP >= 300f)
        // 高下限：10 上内边距 + 顶部行 30 + 统计 4+3行 + 提示区最小占位 + 10 下内边距 ≈ 125 → 取整 150；
        // 且 150 − 抓手 32 = 118 > 顶部行底边 40，抓手永不压到按钮行
        assertTrue(PanelResize.MIN_HEIGHT_DP >= 150f)
    }
}
