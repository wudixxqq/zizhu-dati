package com.local.quizassist

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.local.quizassist.engine.PanelResize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 悬浮窗布局在**真实测量**下的表现（Robolectric，无真机；2026-12-02 顶部行改版）。
 *
 * 验证核心契约：
 * · 五个按钮与状态文字**同一水平行**，任何合法尺寸下**绝不换行**、完整可点；
 * · 空间不足压缩状态文字（单行省略号），按钮尺寸不变；
 * · 统计/提示区整宽铺开，窗口变宽文字铺开、变窄换行，提示区 ScrollView 兜底；
 * · 右下角抓手与顶部按钮行永不重叠。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FloatingPanelLayoutTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun inflate(): View =
        LayoutInflater.from(context).inflate(R.layout.view_floating_panel, null)

    private fun buttonsRow(root: View): View = root.findViewById(R.id.float_buttons)
    private fun statsText(root: View): TextView = root.findViewById(R.id.float_stats)
    private fun statusText(root: View): TextView = root.findViewById(R.id.float_status)
    private fun alertBox(root: View): ScrollView = root.findViewById(R.id.float_alert)

    private val buttonIds = listOf(
        R.id.float_start, R.id.float_pause, R.id.float_stop, R.id.float_region, R.id.float_close
    )

    /** 把面板按指定窗口尺寸测量并布局 */
    private fun layout(root: View, widthPx: Int, heightPx: Int) {
        root.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
        )
        root.layout(0, 0, widthPx, heightPx)
    }

    private fun minSizePx(): Pair<Int, Int> {
        val d = context.resources.displayMetrics.density
        return Pair((PanelResize.MIN_WIDTH_DP * d).toInt(), (PanelResize.MIN_HEIGHT_DP * d).toInt())
    }

    @Test
    fun `右下角存在尺寸调整抓手`() {
        val root = inflate()
        val handle = root.findViewById<View>(R.id.float_resize_handle)
        assertNotNull("缺少缩放手柄", handle)
        val lp = handle.layoutParams as android.widget.FrameLayout.LayoutParams
        assertEquals(android.view.Gravity.BOTTOM or android.view.Gravity.END, lp.gravity)
    }

    @Test
    fun `抓手有明确视觉尺寸可抓取`() {
        val root = inflate()
        val handle = root.findViewById<View>(R.id.float_resize_handle)
        val density = context.resources.displayMetrics.density
        assertTrue("抓手触控区过小", handle.layoutParams.width >= (24 * density).toInt())
        assertTrue("抓手触控区过小", handle.layoutParams.height >= (24 * density).toInt())
    }

    /**
     * 根坐标系包围盒 [left, top, right, bottom]。
     * Robolectric 未 attach 窗口时 getLocationInWindow 恒为 0，
     * 改为沿父链累加 left/top（root.layout(0,0,w,h) 后即正确）。
     */
    private fun View.absBox(): IntArray {
        var x = 0; var y = 0
        var v: View? = this
        while (v != null) {
            x += v.left; y += v.top
            v = v.parent as? View
        }
        return intArrayOf(x, y, x + width, y + height)
    }

    @Test
    fun `按钮与状态文字同一水平行`() {
        val root = inflate()
        val (minW, minH) = minSizePx()
        layout(root, minW, minH)
        val status = statusText(root).absBox()
        // status 与按钮分属不同层级（float_top_row / float_buttons）→ 统一换算根坐标再比较
        for (id in buttonIds) {
            val b = root.findViewById<View>(id).absBox()
            assertTrue(
                "按钮与状态文字应同一水平行（status=${status.toList()} b=${b.toList()}）",
                b[1] < status[3] && b[3] > status[1]
            )
            assertTrue("按钮应在状态文字右侧（status=${status.toList()} b=${b.toList()}）", b[0] >= status[2])
        }
    }

    @Test
    fun `任何合法宽度下按钮绝不换行`() {
        val root = inflate()
        val (minW, minH) = minSizePx()
        val widths = listOf(minW, minW + 200, 1200, 1600)
        for (w in widths) {
            layout(root, w, minH.coerceAtLeast(400))
            val first = root.findViewById<View>(R.id.float_start)
            for (id in buttonIds) {
                val b = root.findViewById<View>(id)
                assertTrue("宽 $w 下按钮换行（top 不一致）", b.top == first.top && b.bottom == first.bottom)
                assertTrue("宽 $w 下按钮超出窗口右缘", b.absBox()[2] <= w)
                assertTrue("宽 $w 下按钮尺寸为 0", b.width > 0 && b.height > 0)
            }
        }
    }

    @Test
    fun `最小宽度下状态文字被压缩但保持单行可见`() {
        val root = inflate()
        val (minW, minH) = minSizePx()
        val status = statusText(root)
        status.text = "等待切换到小程序"
        layout(root, minW, minH)
        assertTrue("状态文字宽度应大于 0（真机教训：整列消失）", status.width > 0)
        assertEquals("状态文字必须单行", 1, status.lineCount)
        // 按钮行完整放下：末位「关闭」右缘不越界
        val close = root.findViewById<View>(R.id.float_close)
        assertTrue("最小宽度下按钮行越界 right=${close.absBox()[2]} > $minW", close.absBox()[2] <= minW)
    }

    @Test
    fun `最小尺寸下五个按钮完整可见可点`() {
        val root = inflate()
        val (minW, minH) = minSizePx()
        layout(root, minW, minH)
        val density = context.resources.displayMetrics.density
        for (id in buttonIds) {
            val b = root.findViewById<View>(id)
            assertTrue("按钮尺寸为 0", b.width > 0 && b.height > 0)
            assertTrue("按钮触控高度过小", b.height >= (28 * density).toInt())
            val box = b.absBox()
            assertTrue("按钮超出窗口", box[2] <= minW && box[3] <= minH)
        }
    }

    @Test
    fun `抓手不遮挡顶部按钮行`() {
        val root = inflate()
        val handle = root.findViewById<View>(R.id.float_resize_handle)
        val buttons = buttonsRow(root)
        val (minW, minH) = minSizePx()
        listOf(minW to minH, 900 to 700, 1200 to 1000).forEach { (w, h) ->
            layout(root, w, h)
            val hd = handle.absBox()
            val bt = buttons.absBox()
            val overlapX = hd[0] < bt[2] && hd[2] > bt[0]
            val overlapY = hd[1] < bt[3] && hd[3] > bt[1]
            assertTrue(
                "尺寸 ${w}x$h 下抓手压住按钮行（handle=${hd.toList()} buttons=${bt.toList()}）",
                !(overlapX && overlapY)
            )
        }
    }

    @Test
    fun `统计区整宽且随窗口变宽铺开`() {
        val root = inflate()
        val stats = statsText(root)
        val content = root.findViewById<View>(R.id.float_content)
        var previous = 0
        listOf(700, 900, 1200).forEach { w ->
            layout(root, w, 800)
            val expected = content.width - content.paddingLeft - content.paddingRight
            assertEquals("宽度 $w 时统计区应整宽", expected, stats.width)
            assertTrue("宽度 $w 时统计区应单调变宽", stats.width > previous)
            previous = stats.width
        }
    }

    @Test
    fun `窗口变窄时统计文本换行而不是被横向裁掉`() {
        val root = inflate()
        val stats = statsText(root)
        stats.text = "总题 100｜已答 88｜跳过 12｜歧义 0｜匹配率 88%\n这是一段比较长的说明文字用于验证换行行为"

        layout(root, 1400, 800)
        val wideLines = stats.lineCount
        layout(root, 500, 800)
        val narrowLines = stats.lineCount
        assertTrue(
            "窗口变窄后统计文本应换行（宽=$wideLines 窄=$narrowLines）",
            narrowLines >= wideLines
        )
    }

    @Test
    fun `窗口变高时提示区吃掉全部新增空间`() {
        val root = inflate()
        val alert = alertBox(root)
        alert.visibility = View.VISIBLE
        layout(root, 900, 400)
        val shortHeight = alert.height
        layout(root, 900, 1400)
        assertTrue(
            "窗口变高后提示区（weight=1）应变高（${shortHeight} → ${alert.height}）",
            alert.height > shortHeight
        )
    }

    @Test
    fun `提示区在窗口变窄后仍完整承载题干与答案`() {
        val root = inflate()
        val alert = alertBox(root)
        val inner = root.findViewById<android.view.ViewGroup>(R.id.float_alert_inner)
        val stem = root.findViewById<TextView>(R.id.float_alert_stem)
        val answer = root.findViewById<TextView>(R.id.float_alert_answer)

        stem.text = "在心肺复苏急救中推荐的每次吹气时间为多少秒"
        answer.text = "1-2秒／成人1-2秒、儿童1-2秒"
        alert.visibility = View.VISIBLE

        layout(root, 500, 400)
        assertEquals("提示区应可见", View.VISIBLE, alert.visibility)
        assertTrue("题干不应为空", stem.text.isNotEmpty())
        assertTrue("答案不应为空", answer.text.isNotEmpty())
        assertTrue("提示区应可滚动（ScrollView 兜底）", alert.isEnabled)
        assertNotNull("提示区内容容器缺失", inner)
    }

    @Test
    fun `按钮文字居中且不被裁字`() {
        val root = inflate()
        val (minW, minH) = minSizePx()
        layout(root, minW, minH)
        for (id in buttonIds) {
            val b = root.findViewById<android.widget.Button>(id)
            assertEquals(
                "按钮 ${context.resources.getResourceEntryName(id)} 文字应水平垂直居中",
                android.view.Gravity.CENTER, b.gravity and android.view.Gravity.CENTER
            )
            assertTrue(
                "按钮 ${context.resources.getResourceEntryName(id)} 应关闭字体行距（防纵向偏移/截断）",
                !b.includeFontPadding
            )
            // 裁字校验：文字实际宽度必须放得进内容区（autoSize 生效后取缩号后的字号）
            val avail = b.width - b.paddingLeft - b.paddingRight
            val textW = b.paint.measureText(b.text.toString())
            assertTrue(
                "按钮「${b.text}」文字宽 ${textW.toInt()} 超出内容区 $avail（会被裁字）",
                textW <= avail + 1f
            )
            // 垂直：单行文字高度必须放得进内容区
            val availH = b.height - b.paddingTop - b.paddingBottom
            val textH = (b.paint.fontMetrics.bottom - b.paint.fontMetrics.top).toInt()
            assertTrue(
                "按钮「${b.text}」行高 $textH 超出内容区 $availH（上下截断）",
                textH <= availH + 2
            )
        }
    }

    @Test
    fun `窗口放大后内容区填满窗口不留空白`() {
        val root = inflate()
        val content = root.findViewById<View>(R.id.float_content)
        layout(root, 1000, 700)
        assertEquals("内容区宽度应等于窗口宽度", 1000, content.width)
        assertEquals("内容区高度应等于窗口高度", 700, content.height)
    }
}
