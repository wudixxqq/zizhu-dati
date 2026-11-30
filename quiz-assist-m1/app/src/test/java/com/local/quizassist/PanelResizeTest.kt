package com.local.quizassist

import com.local.quizassist.engine.PanelResize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 悬浮窗尺寸调整回归（2026-11-29，含持续缩小改造）。
 *
 * 覆盖：宽高同步实时调整、两档最小尺寸钳制（竖排 104×190 / 网格 186×118）、
 * 档位判据一致性（不跳变）、屏幕内回移、内容高度底线。
 */
class PanelResizeTest {

    private val screenW = 1080
    private val screenH = 1920
    private val margin = 24
    private val minW = 156
    private val columnMinH = 190
    private val gridMinW = 234
    private val gridMinH = 118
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
        minW, columnMinH, gridMinW, gridMinH,
        maxW, maxH,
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
        // 起点 (400,300) 宽度已达标 → 猛拖也停在网格最小矩形（两档中的最小面积）
        val r = resize(dx = -9999, dy = -9999)
        assertEquals(gridMinW, r.width)
        assertEquals(gridMinH, r.height)
        // 只拖宽度 → 竖排档宽度下限（高度未动，不进网格）
        val narrow = resize(dx = -9999)
        assertEquals(minW, narrow.width)
        assertEquals(300, narrow.height)
    }

    @Test
    fun `宽度达标时高度可缩到网格下限`() {
        // 从 (400,300) 只向下拖：宽度保持 400 ≥186 → 高度一路可缩到 118
        val r = resize(w = 400, h = 300, dy = -9999)
        assertEquals(400, r.width)
        assertEquals(gridMinH, r.height)
    }

    @Test
    fun `窄面板向下拖高度停住不跳变`() {
        // 宽度 156（竖排最小，<234 网格门槛）：高度请求低于竖排下限 → 停在 190，宽度不受影响
        val r = resize(w = 156, h = 300, dy = -200)
        assertEquals(156, r.width)
        assertEquals(columnMinH, r.height)
    }

    @Test
    fun `对角持续缩小可达网格最小矩形`() {
        // 模拟真实拖拽：连续小步（每步 -10px）从 (400,300) 向左上收缩。
        // 路径：h 触 190 时 w=290 ≥234 → 进入网格阶段 → w 停 234、h 继续到 118
        var w = 400
        var h = 300
        var maxJump = 0
        repeat(80) {
            val r = resize(w = w, h = h, dx = -10, dy = -10)
            maxJump = maxOf(maxJump, kotlin.math.abs(r.width - w), kotlin.math.abs(r.height - h))
            w = r.width
            h = r.height
        }
        assertEquals(gridMinW, w)
        assertEquals(gridMinH, h)
        // 无跳变：每一步尺寸变化不超过一步拖拽位移 + 钳制余量
        assertTrue("出现尺寸跳变 maxJump=$maxJump", maxJump <= 12)
    }

    @Test
    fun `网格档内收宽度只会停住不会让高度弹回`() {
        // (234,118) 已是网格最小矩形：继续向左拖宽度 → 宽度停在门槛、高度保持 118（不弹回 190）
        val r = resize(w = 234, h = 118, dx = -10)
        assertEquals(gridMinW, r.width)
        assertEquals(gridMinH, r.height)
    }

    @Test
    fun `加宽后向下拖可进入网格档`() {
        // (156,190) 竖排最小 → 加宽到 250（仍竖排）→ 向下拖：高度可破 190 进入网格
        val widened = resize(w = 156, h = 190, dx = 94)
        assertEquals(250, widened.width)
        assertEquals(columnMinH, widened.height)   // 高度没动，仍是竖排档
        val shrunk = resize(w = 250, h = 190, dy = -30)
        assertEquals(160, shrunk.height)           // 已入网格档，无弹回
    }

    @Test
    fun `useGrid 判据`() {
        // 宽度达标 + 高度低于竖排下限 → 网格
        assertTrue(PanelResize.useGrid(234, 118, gridMinW, columnMinH))
        assertTrue(PanelResize.useGrid(400, 150, gridMinW, columnMinH))
        // 宽度不足或高度未破竖排下限 → 竖排
        assertEquals(false, PanelResize.useGrid(233, 118, gridMinW, columnMinH))
        assertEquals(false, PanelResize.useGrid(234, 190, gridMinW, columnMinH))
        // 自洽：resize 钳制后的任何矩形，useGrid 判出的档位都能完整放下四个按钮与文本列
        val r = resize(dx = -9999, dy = -9999)
        assertTrue(PanelResize.useGrid(r.width, r.height, gridMinW, columnMinH))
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
            userHeight = 300, contentHeight = 500, minHeight = columnMinH, maxHeight = maxH
        )
        assertEquals(500, h)
    }

    @Test
    fun `内容更矮时保留用户设定的高度`() {
        // 用户放大到 800px，内容只要 200px → 保留用户尺寸（用户可自由放大面板）
        val h = PanelResize.effectiveHeight(
            userHeight = 800, contentHeight = 200, minHeight = columnMinH, maxHeight = maxH
        )
        assertEquals(800, h)
    }

    @Test
    fun `高度始终不小于最小高度`() {
        val h = PanelResize.effectiveHeight(
            userHeight = 10, contentHeight = 10, minHeight = columnMinH, maxHeight = maxH
        )
        assertEquals(columnMinH, h)
    }

    @Test
    fun `高度不超过屏幕可用高度`() {
        val h = PanelResize.effectiveHeight(
            userHeight = 99999, contentHeight = 99999, minHeight = columnMinH, maxHeight = maxH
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
    fun `默认尺寸贴顶且横向占满最大可用`() {
        // 1080×1920，边距 24，固定高 400px，网格最小高 118dp×density(取 118px 简化) → y=0 无间隙
        val r = PanelResize.defaultSize(1080, 1920, 400, 24, 118)
        assertEquals(0, r.y)                                   // Y 轴起点，无间隙
        assertEquals(24, r.x)                                  // 左边缘距
        assertEquals(1080 - 24 * 2, r.width)                   // 横向最大可用
        assertEquals(400, r.height)                            // 纵向固定 400px
    }

    @Test
    fun `默认高度低于网格下限时抬升到网格下限`() {
        // 超高密度屏：400px < gridMinHeightPx → 高度钳到网格下限，避免 2×2 按钮被裁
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
            val r = PanelResize.defaultSize(sw, sh, fixedH, 24, 118)
            assertEquals("y 必须贴顶", 0, r.y)
            assertTrue("宽 $sw 下右缘越界 right=${r.x + r.width}", r.x + r.width <= sw)
            assertTrue("高 $sh 下下缘越界 bottom=${r.y + r.height}", r.y + r.height <= sh)
            assertTrue("尺寸非法 w=${r.width} h=${r.height}", r.width > 0 && r.height > 0)
        }
    }

    @Test
    fun `两档最小尺寸常量的数学依据`() {
        // 竖排档：文本列保底 48 + 按钮列 74 + 列间距 10 + 内边距 20 = 152dp → 宽下限 ≥152dp
        //         （真机教训：104dp 时 info 实测宽 0，文字整列消失）
        assertTrue(PanelResize.MIN_WIDTH_DP >= 156f)
        // 竖排高下限：10 上内边距 + 5×34+4×4=186 按钮（含「关闭」）+ 32 抓手净空 = 228dp
        assertTrue(PanelResize.MIN_HEIGHT_DP >= 228f)
        // 网格档：文本列保底 48 + 网格实测 156 + 间距 10 + 内边距 20 = 234dp；2×3 三行 3×34+2×4 + 10 + 32 = 152dp
        assertTrue(PanelResize.GRID_MIN_WIDTH_DP >= 234f)
        assertTrue(PanelResize.GRID_MIN_HEIGHT_DP >= 152f)
        // 持续缩小能力：两档面积都显著小于旧下限 200×190
        assertTrue(
            "网格档面积应小于旧 200×190 下限",
            PanelResize.GRID_MIN_WIDTH_DP * PanelResize.GRID_MIN_HEIGHT_DP < 200f * 190f
        )
    }
}
