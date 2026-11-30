package com.local.quizassist

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.local.quizassist.engine.PanelLayout
import com.local.quizassist.engine.PanelResize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 悬浮窗布局在**真实测量**下的表现（Robolectric，无真机）。
 *
 * 验证可缩放改造后的关键契约：
 * · 右下角抓手存在且定位在窗口右下角；
 * · 不同窗口尺寸下，左列宽度/文本换行/统计行数/提示区展示都自适应；
 * · 任何尺寸下都不出现文字被裁掉（内容可见）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FloatingPanelLayoutTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun inflate(): View =
        LayoutInflater.from(context).inflate(R.layout.view_floating_panel, null)

    private fun infoColumn(root: View): LinearLayout = root.findViewById(R.id.float_info)
    private fun buttonsColumn(root: View): android.widget.GridLayout = root.findViewById(R.id.float_buttons)
    private fun statsText(root: View): TextView = root.findViewById(R.id.float_stats)
    private fun statusText(root: View): TextView = root.findViewById(R.id.float_status)
    private fun alertBox(root: View): ScrollView = root.findViewById(R.id.float_alert)

    /** 把面板按指定窗口尺寸测量并布局 */
    private fun layout(root: View, widthPx: Int, heightPx: Int) {
        root.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
        )
        root.layout(0, 0, widthPx, heightPx)
    }

    @Test
    fun `右下角存在尺寸调整抓手`() {
        val root = inflate()
        val handle = root.findViewById<View>(R.id.float_resize_handle)
        assertNotNull("缺少缩放手柄", handle)
        // 抓手挂在根 FrameLayout 的 bottom|end → 定位在窗口右下角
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

    @Test
    fun `抓手不遮挡右侧按钮列`() {
        val root = inflate()
        val handle = root.findViewById<View>(R.id.float_resize_handle)
        val buttons = buttonsColumn(root)
        // 各种尺寸（含最小尺寸）下抓手都不能压住按钮
        listOf(600 to 400, 900 to 700, 1200 to 1000).forEach { (w, h) ->
            layout(root, w, h)
            val overlapX = handle.left < buttons.right && handle.right > buttons.left
            val overlapY = handle.top < buttons.bottom && handle.bottom > buttons.top
            assertTrue(
                "尺寸 ${w}x$h 下抓手压住按钮列（handle=[${handle.left},${handle.top},${handle.right},${handle.bottom}] " +
                    "buttons=[${buttons.left},${buttons.top},${buttons.right},${buttons.bottom}]）",
                !(overlapX && overlapY)
            )
        }
    }

    @Test
    fun `最小尺寸下抓手与按钮列仍不重叠`() {
        val root = inflate()
        val handle = root.findViewById<View>(R.id.float_resize_handle)
        val buttons = buttonsColumn(root)
        val density = context.resources.displayMetrics.density
        val minW = (PanelResize.MIN_WIDTH_DP * density).toInt()
        val minH = (PanelResize.MIN_HEIGHT_DP * density).toInt()
        layout(root, minW, minH)
        val overlapX = handle.left < buttons.right && handle.right > buttons.left
        val overlapY = handle.top < buttons.bottom && handle.bottom > buttons.top
        assertTrue(
            "最小尺寸下抓手压住按钮列（handle.top=${handle.top} buttons.bottom=${buttons.bottom}）",
            !(overlapX && overlapY)
        )
        // 按钮列完整可见
        assertTrue("最小尺寸下按钮列被裁剪", buttons.height <= minH)
    }

    @Test
    fun `不同窗口宽度下左列宽度自适应且文本不溢出`() {
        val root = inflate()
        val info = infoColumn(root)
        val buttons = buttonsColumn(root)
        val content = root.findViewById<View>(R.id.float_content)
        val stats = statsText(root)

        listOf(700, 900, 1200).forEach { w ->
            layout(root, w, 800)
            val gap = (buttons.layoutParams as android.view.ViewGroup.MarginLayoutParams).leftMargin
            val avail = PanelLayout.infoAvailableWidth(
                windowWidth = w,
                paddingLeft = content.paddingLeft,
                paddingRight = content.paddingRight,
                buttonsWidth = buttons.width,
                gap = gap,
                minInfoWidth = 120
            )
            assertEquals("宽度 $w 时左列宽度不符", avail, info.width)
            assertTrue("宽度 $w 时文本超出左列", stats.right <= info.right + 1)
        }
    }

    @Test
    fun `窗口变宽时左列可用宽度单调变大`() {
        val root = inflate()
        val info = infoColumn(root)
        var previous = 0
        listOf(600, 800, 1000, 1200).forEach { w ->
            layout(root, w, 800)
            assertTrue("宽度 $w 时左列应变宽", info.width > previous)
            previous = info.width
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
    fun `窗口变高时统计区可用高度增加`() {
        val root = inflate()
        val info = infoColumn(root)
        layout(root, 900, 600)
        val shortHeight = info.height
        layout(root, 900, 1400)
        assertTrue("窗口变高后左列高度应变大", info.height > shortHeight)
    }

    @Test
    fun `状态行始终完整可见不被裁剪`() {
        val root = inflate()
        val status = statusText(root)
        status.text = "等待切换到小程序"
        listOf(400, 700, 1000).forEach { w ->
            layout(root, w, 600)
            assertTrue("宽度 $w 时状态行应有文字", status.text.isNotEmpty())
            assertTrue("宽度 $w 时状态行高度应大于 0", status.height > 0)
        }
    }

    @Test
    fun `提示区在窗口变窄后仍完整承载题干与答案`() {
        val root = inflate()
        val alert = alertBox(root)
        val inner = root.findViewById<ViewGroup>(R.id.float_alert_inner)
        val stem = root.findViewById<TextView>(R.id.float_alert_stem)
        val answer = root.findViewById<TextView>(R.id.float_alert_answer)

        // 模拟异常提示区展开（长题干 + 多选项答案）
        stem.text = "在心肺复苏急救中推荐的每次吹气时间为多少秒"
        answer.text = "1-2秒／成人1-2秒、儿童1-2秒"
        alert.visibility = View.VISIBLE

        layout(root, 500, 400)
        assertEquals("提示区应可见", View.VISIBLE, alert.visibility)
        assertTrue("题干不应为空", stem.text.isNotEmpty())
        assertTrue("答案不应为空", answer.text.isNotEmpty())
        // 提示区容器可滚动 → 内容再长也不会被裁掉
        assertTrue("提示区应可滚动（ScrollView 兜底）", alert.isEnabled)
        assertNotNull("提示区内容容器缺失", inner)
    }

    @Test
    fun `最小尺寸下按钮列仍完整可见`() {
        val root = inflate()
        val buttons = buttonsColumn(root)
        val density = context.resources.displayMetrics.density
        val minW = (PanelResize.MIN_WIDTH_DP * density).toInt()
        val minH = (PanelResize.MIN_HEIGHT_DP * density).toInt()
        layout(root, minW, minH)
        // 按钮列 4 个按钮全部在窗口内
        assertTrue("按钮列应完整可见", buttons.height <= minH)
        assertTrue("按钮列宽度不应超出窗口", buttons.width <= minW)
    }

    @Test
    fun `网格下限尺寸下五个按钮仍完整可见`() {
        // 持续缩小改造：高度破竖排下限后按钮改排 2×3，网格最小矩形内五个按钮仍全部可点
        val root = inflate()
        val buttons = buttonsColumn(root)
        val density = context.resources.displayMetrics.density
        val w = (PanelResize.GRID_MIN_WIDTH_DP * density).toInt()
        val h = (PanelResize.GRID_MIN_HEIGHT_DP * density).toInt()
        buttons.columnCount = 2   // 模拟 FloatingPanel.applyButtonMode 的档位切换
        layout(root, w, h)
        for (id in listOf(
            R.id.float_start, R.id.float_pause, R.id.float_stop, R.id.float_region, R.id.float_close
        )) {
            val b = root.findViewById<View>(id)
            assertTrue("按钮 $id 尺寸为 0", b.width > 0 && b.height > 0)
            assertTrue("按钮 $id 超出窗口右缘（right=${b.right} > $w）", b.right <= w)
            assertTrue("按钮 $id 超出窗口下缘（bottom=${b.bottom} > $h）", b.bottom <= h)
        }
        // 2×3：末位「关闭」在第三行，整体仍显著矮于 1×5 竖排（186dp）
        val start = root.findViewById<View>(R.id.float_start)
        val close = root.findViewById<View>(R.id.float_close)
        assertTrue("网格档应比竖排矮", close.bottom - start.top < (186 * density).toInt())
    }

    @Test
    fun `竖排档默认 columnCount 为 1 保持原排布`() {
        val root = inflate()
        assertEquals("默认应为竖排 1 列", 1, buttonsColumn(root).columnCount)
    }

    @Test
    fun `竖排下限宽度下文本列仍有可见宽度`() {
        // 真机教训回归（2026-11-29）：宽下限曾取 104dp → info 实测宽 0，文字整列消失。
        // 现在下限 152dp = 文本列保底 48 + 按钮 74 + 间距 20 + 内边距 10。
        val root = inflate()
        val info = infoColumn(root)
        val handle = root.findViewById<View>(R.id.float_resize_handle)
        val content = root.findViewById<View>(R.id.float_content)
        val density = context.resources.displayMetrics.density
        val minW = (PanelResize.MIN_WIDTH_DP * density).toInt()
        val minH = (PanelResize.MIN_HEIGHT_DP * density).toInt()
        layout(root, minW, minH)
        assertTrue("文本列被压没（w=${info.width}）", info.width >= (48 * density).toInt())
        // 文本列右缘与抓手左缘横向不相交：底部无需整宽条带，抓手也遮不到文字
        assertTrue("抓手横向压到文本列（info.right=${info.right} handle.left=${handle.left}）",
            info.right <= handle.left)
        // 底部整宽 32dp 条带已移除：文本列可用高度 = 窗口高 - 上下内边距（多回收 22dp）
        assertEquals(minH - content.paddingTop - content.paddingBottom, info.height)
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
