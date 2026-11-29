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
        override fun onStart() { starts++ }
        override fun onPause() { pauses++ }
        override fun onResume() { resumes++ }
        override fun onStop() { stops++ }
        override fun onRegionToggle() { regionToggles++ }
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
    fun `区域按钮三态文案随模式切换不抛异常`() {
        val panel = FloatingPanel(context, RecordingCallbacks())
        panel.show()
        panel.updateRegionMode(com.local.quizassist.engine.RecognitionRegion.Mode.OFF)
        panel.updateRegionMode(com.local.quizassist.engine.RecognitionRegion.Mode.EDIT)
        panel.updateRegionMode(com.local.quizassist.engine.RecognitionRegion.Mode.LOCK)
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

        // MotionEvent.obtain(downTime, eventTime, action, x, y, metaState)
        handle.dispatchTouchEvent(
            MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_DOWN, 0f, 0f, 0)
        )
        handle.dispatchTouchEvent(
            MotionEvent.obtain(0L, 100L, MotionEvent.ACTION_MOVE, 100f, 80f, 0)
        )
        assertTrue(
            "拖拽抓手后面板宽度应变化（before=$beforeW after=${lp.width}）",
            lp.width != beforeW
        )
        assertTrue(
            "拖拽抓手后面板高度应变化（before=$beforeH after=${lp.height}）",
            lp.height != beforeH
        )
        panel.hide()
    }
}
