package com.local.quizassist.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import com.local.quizassist.R
import com.local.quizassist.engine.PanelMask
import com.local.quizassist.engine.model.FlowState
import com.local.quizassist.engine.model.QuizStats

/**
 * M4 悬浮窗控制面板：开始 / 暂停 / 停止 / 实时状态。
 *
 * 合规：停止按钮即时生效（主循环每步检查标志）；
 * 窗口可拖动，避免遮挡小程序题目区（默认靠右下）。
 */
@SuppressLint("InflateParams")
class FloatingPanel(
    private val context: Context,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun onStart()
        fun onPause()
        fun onResume()
        fun onStop()
    }

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val handler = Handler(Looper.getMainLooper())

    private var rootView: View? = null
    private var statusText: TextView? = null
    private var statsText: TextView? = null
    private var startButton: Button? = null
    private var pauseButton: Button? = null

    private var layoutParams: WindowManager.LayoutParams? = null

    /** 上报面板实际边界（显示后与拖动时调用） */
    private fun reportBounds(view: View) {
        // 窗口视图尚未完成首次布局时宽高为 0，此时上报会得到退化矩形（等于没过滤）——真机踩坑
        if (view.width <= 0 || view.height <= 0) return
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        // 注意：必须写到 PanelMask.activeBounds——CaptureCoordinator 读的是它。
        // 之前误写到 FloatingPanel.screenBounds，两个字段没接上，遮罩从未生效（真机踩坑）。
        PanelMask.activeBounds = PanelMask.RectI(
            loc[0], loc[1], loc[0] + view.width, loc[1] + view.height
        )
    }

    /**
     * 定时刷新边界：view.post 在窗口首次布局前执行会拿到 0×0，
     * 所以显示期间周期性重报，保证遮罩始终有效。
     * 首次布局后把面板放到右下角（避开题目区），之后用户可自由拖动。
     */
    private val boundsRefresher = object : Runnable {
        override fun run() {
            rootView?.let { v ->
                if (!positioned) {
                    positioned = true
                    layoutParams?.let { lp ->
                        val dm = context.resources.displayMetrics
                        lp.x = (dm.widthPixels - v.width - 16).coerceAtLeast(0)
                        lp.y = (dm.heightPixels - v.height - 220).coerceAtLeast(0)
                        runCatching { windowManager.updateViewLayout(v, lp) }
                    }
                }
                reportBounds(v)
            }
            handler.postDelayed(this, 2000)
        }
    }

    /** 是否已完成首次定位（放到右下角） */
    private var positioned = false

    /** 拖动基准点（增量式计算位移） */
    private var lastRawX = 0f
    private var lastRawY = 0f

    /** 当前是否处于暂停态（决定「开始」按钮执行启动还是继续） */
    @Volatile
    private var isPaused = false

    fun show() {
        if (rootView != null) return
        val view = LayoutInflater.from(context).inflate(R.layout.view_floating_panel, null)
        statusText = view.findViewById(R.id.float_status)
        statsText = view.findViewById(R.id.float_stats)
        startButton = view.findViewById(R.id.float_start)
        pauseButton = view.findViewById(R.id.float_pause)

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            // 必须用 TOP|START（绝对坐标）：原先用 BOTTOM|END 时 x/y 是「距右/下边缘的偏移」，
            // 却写入了屏幕绝对坐标 → 往左拖面板反而往右走（真机实测）。
            gravity = Gravity.TOP or Gravity.START
            x = 16
            y = 160
        }

        startButton?.setOnClickListener {
            // 暂停后两个按钮都显示「开始」：第一个按钮也必须执行「继续」。
            // （旧实现只看第二个按钮的文字，导致暂停后点第一个「开始」毫无反应——真机实测踩坑）
            if (isPaused) callbacks.onResume() else callbacks.onStart()
        }
        pauseButton?.setOnClickListener {
            if (isPaused) callbacks.onResume() else callbacks.onPause()
        }
        view.findViewById<Button>(R.id.float_stop).setOnClickListener {
            callbacks.onStop()
        }
        // 拖动：增量式跟随（dx/dy 累加），丢失个别 MOVE 事件也不会跳变
        view.setOnTouchListener { v, event ->
            when (event.action) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    lastRawX = event.rawX
                    lastRawY = event.rawY
                    false   // 不消费 DOWN，按钮仍可正常点击
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - lastRawX).toInt()
                    val dy = (event.rawY - lastRawY).toInt()
                    lastRawX = event.rawX
                    lastRawY = event.rawY
                    layoutParams?.let { lp ->
                        val dm = context.resources.displayMetrics
                        val maxX = (dm.widthPixels - v.width).coerceAtLeast(0)
                        val maxY = (dm.heightPixels - v.height).coerceAtLeast(0)
                        lp.x = (lp.x + dx).coerceIn(0, maxX)
                        lp.y = (lp.y + dy).coerceIn(0, maxY)
                        windowManager.updateViewLayout(v, lp)
                        reportBounds(v)
                    }
                    true
                }
                else -> false
            }
        }

        rootView = view
        runCatching { windowManager.addView(view, layoutParams) }
            .onSuccess {
                // 布局完成后定时上报边界（OCR 面板遮罩用）
                handler.postDelayed(boundsRefresher, 300)
            }
            .onFailure { rootView = null }
    }

    fun hide() {
        handler.removeCallbacks(boundsRefresher)
        rootView?.let { runCatching { windowManager.removeView(it) } }
        rootView = null
        PanelMask.activeBounds = null
    }

    fun updateState(state: FlowState) {
        handler.post {
            isPaused = state == FlowState.PAUSED
            val label = when (state) {
                FlowState.IDLE -> "空闲"
                FlowState.CAPTURING -> "识别中"
                FlowState.PARSING -> "解析中"
                FlowState.MATCHING -> "匹配中"
                FlowState.CLICKING -> "点击选项"
                FlowState.TURNING -> "翻页中"
                FlowState.PAUSED -> "已暂停"
                FlowState.STOPPED -> "已停止"
                FlowState.WAITING_TARGET -> "等待切换到小程序"
            }
            statusText?.text = label
            pauseButton?.text = if (isPaused) {
                context.getString(R.string.btn_resume)
            } else {
                context.getString(R.string.btn_pause)
            }
        }
    }

    /** 暂停原因/状态说明可能较长（如候选题干列表），不能截太短 */
    fun updateStats(stats: QuizStats, message: String) {
        handler.post {
            statsText?.text = "${stats}\n${message.take(260)}"
        }
    }
}
