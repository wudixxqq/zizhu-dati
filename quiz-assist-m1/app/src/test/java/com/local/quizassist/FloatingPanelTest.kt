package com.local.quizassist

import android.content.Context
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.local.quizassist.engine.model.FlowState
import com.local.quizassist.engine.model.QuizStats
import com.local.quizassist.ui.FloatingPanel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowWindowManagerImpl

/**
 * 悬浮窗（FloatingPanel）冒烟与行为回归（Robolectric，无真机）。
 *
 * 覆盖可缩放改造后必须保持的原有功能：
 * · 显示/隐藏、状态与统计文本更新、异常提示区展示、区域按钮三态均正常；
 * · 拖动右下角抓手后面板尺寸由用户接管（显式像素宽高）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FloatingPanelTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private class RecordingCallbacks : FloatingPanel.Callbacks {
        var starts = 0
        var pauses = 0
        var resumes = 0
        var stops = 0
        var regionToggles = 0
        var closes = 0
        override fun onStart() { starts++ }
        override fun onPause() { pauses++ }
        override fun onResume() { resumes++ }
        override fun onStop() { stops++ }
        override fun onRegionToggle() { regionToggles++ }
        override fun onClose() { closes++ }
    }

    /** 取悬浮窗根视图（Robolectric 的 WindowManager shadow 记录了已添加的视图） */
    private fun panelRoot(): View? {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val shadow = Shadows.shadowOf(wm)
        return (shadow as? ShadowWindowManagerImpl)?.views?.firstOrNull()
    }

    @Test
    fun `显示后可隐藏且不抛异常`() {
        val panel = FloatingPanel(context, RecordingCallbacks())
        panel.show()
        assertNotNull("悬浮窗应已添加到窗口", panelRoot())
        panel.updateState(FlowState.IDLE)
        panel.updateStats(QuizStats(), "开始练习")
        panel.hide()
        panel.hide()   // 重复隐藏应安全
    }

    @Test
    fun `状态更新与统计文本更新不抛异常`() {
        val panel = FloatingPanel(context, RecordingCallbacks())
        panel.show()
        listOf(
            FlowState.IDLE, FlowState.CAPTURING, FlowState.PARSING, FlowState.MATCHING,
            FlowState.CLICKING, FlowState.TURNING, FlowState.PAUSED, FlowState.STOPPED,
            FlowState.WAITING_TARGET
        ).forEach { panel.updateState(it) }
        panel.updateStats(QuizStats(), "总题 10｜已答 8｜跳过 2｜歧义 0｜匹配率 80%")
        panel.hide()
    }

    @Test
    fun `异常提示区展示后答案完整保留`() {
        val panel = FloatingPanel(context, RecordingCallbacks())
        panel.show()
        panel.showAlert(
            "在心肺复苏急救中推荐的每次吹气时间为多少秒",
            listOf("1-2秒"),
            "B",
            "答案未确认"
        )
        ShadowLooper.idleMainLooper()   // showAlert 走 handler.post，需驱动主线程队列

        val root = panelRoot()
        assertNotNull("悬浮窗根视图缺失", root)
        val answer = root!!.findViewById<TextView>(R.id.float_alert_answer)
        assertNotNull("异常提示区答案视图缺失", answer)
        assertTrue("答案内容不应为空", answer.text.isNotEmpty())
        assertTrue("答案应包含正确答案", answer.text.contains("1-2秒"))
        panel.hide()
    }

    @Test
    fun `关闭按钮点击触发 onClose 回调`() {
        val cb = RecordingCallbacks()
        val panel = FloatingPanel(context, cb)
        panel.show()
        val close = panelRoot()!!.findViewById<TextView>(R.id.float_close)
        close.performClick()
        org.junit.Assert.assertEquals("点「关闭」应恰好触发一次 onClose", 1, cb.closes)
        panel.hide()
    }

    @Test
    fun `区域按钮三态文案随模式切换不抛异常`() {
        val panel = FloatingPanel(context, RecordingCallbacks())
        panel.show()
        panel.updateRegionMode(com.local.quizassist.engine.RecognitionRegion.Mode.OFF)
        panel.updateRegionMode(com.local.quizassist.engine.RecognitionRegion.Mode.EDIT)
        panel.updateRegionMode(com.local.quizassist.engine.RecognitionRegion.Mode.LOCK)
        panel.hide()
    }

    @Test
    fun `网格态切回竖排不崩溃且重排为单列`() {
        // 真机崩溃回归（2026-11-29 20:12）：GridLayout 布局时会把自动分配的行列下标写回子 View
        // LayoutParams，2×2 态下直接 columnCount=1 触发框架校验异常——网格态拖回高面板必现。
        // setGridColumns 改列数前重置子 View 行列，必须覆盖 2→1 与 1→2→1 往返。
        val panel = FloatingPanel(context, RecordingCallbacks())
        panel.show()
        val grid = panelRoot()!!.findViewById<android.widget.GridLayout>(R.id.float_buttons)
        val d = context.resources.displayMetrics.density
        val gw = (156 * d).toInt()
        val gh = (148 * d).toInt()
        fun relayout() {
            grid.measure(
                View.MeasureSpec.makeMeasureSpec(gw, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(gh, View.MeasureSpec.EXACTLY)
            )
            grid.layout(0, 0, gw, gh)
        }

        panel.setGridColumns(grid, 2)
        relayout()
        panel.setGridColumns(grid, 1)    // 旧实现（直接改 columnCount）在这里抛 IllegalArgumentException
        relayout()
        val start = grid.findViewById<View>(R.id.float_start)
        val region = grid.findViewById<View>(R.id.float_region)
        org.junit.Assert.assertEquals("竖排档四个按钮应同列", start.left, region.left)
        assertTrue("竖排档区域按钮应在开始按钮下方", region.top > start.top)

        panel.setGridColumns(grid, 2)    // 再回网格：仍须正确排成 2×2
        relayout()
        val pause = grid.findViewById<View>(R.id.float_pause)
        assertTrue("网格档暂停按钮应排到第二列", pause.left > start.left)
        panel.hide()
    }

    @Test
    fun `运行态答案预览段为绿色且只覆盖答案段`() {
        val panel = FloatingPanel(context, RecordingCallbacks())
        panel.show()
        panel.updateStatsWithAnswer(QuizStats(total = 5, answered = 3), "题干预览文字", "A/B/C/D")
        ShadowLooper.idleMainLooper()
        val stats = panelRoot()!!.findViewById<TextView>(R.id.float_stats)
        val text = stats.text
        // TextView 默认 BufferType.NORMAL 会把传入的 SpannableString 拷成 Spanned 缓冲——断言按接口取
        assertTrue("应为 Spanned 以局部分色", text is android.text.Spanned)
        val spans = (text as android.text.Spanned).getSpans(
            0, text.length, android.text.style.ForegroundColorSpan::class.java
        )
        assertEquals("答案段应恰好一个着色 Span", 1, spans.size)
        val span = spans[0]
        assertEquals(
            "着色范围必须正好是「答案：…」段",
            "答案：A/B/C/D",
            text.subSequence(text.getSpanStart(span), text.getSpanEnd(span)).toString()
        )
        assertEquals("绿色 #7CD97C", 0xFF7CD97C.toInt(), span.foregroundColor)
        // 题干段不在着色范围内（保持原色）
        assertTrue("题干预览不应被着色", text.toString().indexOf("题干预览文字") < text.getSpanStart(span))
        panel.hide()
    }

    @Test
    fun `按钮状态高亮随 FlowState 切换且互不残留`() {
        val panel = FloatingPanel(context, RecordingCallbacks())
        panel.show()
        val root = panelRoot()!!
        val start = root.findViewById<TextView>(R.id.float_start)
        val pause = root.findViewById<TextView>(R.id.float_pause)
        val stop = root.findViewById<TextView>(R.id.float_stop)

        fun tint(v: TextView) = v.backgroundTintList?.defaultColor

        // 运行态 → 开始绿，其余还原默认
        panel.updateState(FlowState.CAPTURING)
        ShadowLooper.idleMainLooper()
        assertEquals(FloatingPanel.TINT_RUNNING.defaultColor, tint(start))
        org.junit.Assert.assertNotEquals(FloatingPanel.TINT_PAUSED.defaultColor, tint(pause))
        org.junit.Assert.assertNotEquals(FloatingPanel.TINT_STOPPED.defaultColor, tint(stop))

        // 暂停态 → 暂停黄，开始色撤销（不残留）
        panel.updateState(FlowState.PAUSED)
        ShadowLooper.idleMainLooper()
        assertEquals(FloatingPanel.TINT_PAUSED.defaultColor, tint(pause))
        org.junit.Assert.assertNotEquals(FloatingPanel.TINT_RUNNING.defaultColor, tint(start))

        // 停止态 → 停止红，暂停黄撤销
        panel.updateState(FlowState.STOPPED)
        ShadowLooper.idleMainLooper()
        assertEquals(FloatingPanel.TINT_STOPPED.defaultColor, tint(stop))
        org.junit.Assert.assertNotEquals(FloatingPanel.TINT_PAUSED.defaultColor, tint(pause))

        // 回到运行态 → 开始绿，停止红撤销（无样式冲突）
        panel.updateState(FlowState.CLICKING)
        ShadowLooper.idleMainLooper()
        assertEquals(FloatingPanel.TINT_RUNNING.defaultColor, tint(start))
        org.junit.Assert.assertNotEquals(FloatingPanel.TINT_STOPPED.defaultColor, tint(stop))
        panel.hide()
    }

    @Test
    fun `抓手拖拽后窗口尺寸由用户接管`() {
        val panel = FloatingPanel(context, RecordingCallbacks())
        panel.show()
        val root = panelRoot()
        assertNotNull("悬浮窗应已添加到窗口", root)

        val handle = root!!.findViewById<View>(R.id.float_resize_handle)
        assertNotNull("缺少抓手", handle)

        // 悬浮窗尺寸存放在 WindowManager.LayoutParams（显式像素宽高）
        val lp = root.layoutParams as WindowManager.LayoutParams
        val beforeW = lp.width
        val beforeH = lp.height
        assertTrue("初始宽度应为显式像素值", beforeW > 0)

        // 默认宽度已是「X 轴最大可用值」，向外拖会被上限钳住；向内拖（缩小）才反映真实的接管调整。
        handle.dispatchTouchEvent(
            MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_DOWN, 0f, 0f, 0)
        )
        handle.dispatchTouchEvent(
            MotionEvent.obtain(0L, 100L, MotionEvent.ACTION_MOVE, -100f, -80f, 0)
        )
        assertTrue(
            "拖拽抓手后面板宽度应变化（before=$beforeW after=${lp.width}）",
            lp.width != beforeW
        )
        assertTrue(
            "拖拽抓手后面板高度应变化（before=$beforeH after=${lp.height}）",
            lp.height != beforeH
        )
        // 默认贴顶：拖拽前 y=0（Y 轴起点无间隙）
        org.junit.Assert.assertEquals(0, lp.y)
        panel.hide()
    }
}
