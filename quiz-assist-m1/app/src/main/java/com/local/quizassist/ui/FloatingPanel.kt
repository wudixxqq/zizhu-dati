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
        /** 手动识别区域三态切换（关↔编辑↔锁定） */
        fun onRegionToggle()
    }

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val handler = Handler(Looper.getMainLooper())

    private var rootView: View? = null
    private var statusText: TextView? = null
    private var statsText: TextView? = null
    private var startButton: Button? = null
    private var pauseButton: Button? = null
    private var alertBox: View? = null
    private var alertStem: TextView? = null
    private var alertAnswer: TextView? = null
    private var regionButton: Button? = null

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
        alertBox = view.findViewById(R.id.float_alert)
        alertStem = view.findViewById(R.id.float_alert_stem)
        alertAnswer = view.findViewById(R.id.float_alert_answer)
        regionButton = view.findViewById<Button>(R.id.float_region).apply {
            setOnClickListener { callbacks.onRegionToggle() }
        }
        updateRegionMode(com.local.quizassist.engine.RecognitionRegion.mode)

        // 分辨率适配：左列文本上限 = 屏宽 - 按钮区(74dp) - 间隔/内边距(≈46dp)，窄屏动态收紧，
        // 保证右侧「开始/暂停/停止」在任何设备上都完整可见、可点击（长题干挤出屏幕的兜底防线）。
        val dm = context.resources.displayMetrics
        val textMaxDp = (dm.widthPixels / dm.density - 140f).coerceAtLeast(100f)
        val textMaxPx = (textMaxDp * dm.density).toInt()
        listOf(statusText, statsText, alertStem, alertAnswer)
            .forEach { it?.maxWidth = textMaxPx }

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
        stopAlertTone()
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
            // 恢复运行（非暂停态）→ 异常提示区自动收起
            if (state != FlowState.PAUSED) alertBox?.visibility = View.GONE
        }
    }

    /**
     * 异常提示区展示规则（2026-11-28 更新）：
     * ① 原因类内容完全不展示；② 题干严格 ≤50 字直接截断；
     * ③ 所有正确答案完整展示；声音由暂停/错误口统一触发（playAlertTone）。
     * 触发方 = QuizFlowController.onAlert（答案无法确认 / 答案区域交互异常 / 停滞）。
     */
    fun showAlert(stem: String, answers: List<String>, letters: String, reason: String) {
        handler.post {
            alertStem?.text = "题干：${AlertText.stem(stem)}"
            alertAnswer?.text = "答案：" +
                (AlertText.answers(answers, letters) ?: "未定（相似题未区分或题库未收录）")
            alertBox?.visibility = View.VISIBLE
        }
    }

    /** 提示音总时长：固定 8 秒（间隔 420ms 的循环 beep） */
    private val alertToneMs = 8_000L

    /** 播放中标志：8 秒窗口内的重复触发一律忽略（防叠放/防打断），播完自动复位 */
    @Volatile
    private var tonePlaying = false
    private var toneGen: android.media.ToneGenerator? = null

    /**
     * 异常/暂停提示音：固定 8 秒，走系统媒体音量，无需额外权限。
     * 触发口（PracticeSession）：所有自动暂停 onPause、致命错误 onFatalError、启动失败。
     * 稳定性：主线程 Handler 驱动（拖动面板不中断）；播放期间重复触发被去重；
     * hide() 时立即停止并释放，不留残音。
     */
    fun playAlertTone() {
        handler.post {
            if (tonePlaying) return@post
            val tone = runCatching {
                android.media.ToneGenerator(android.media.AudioManager.STREAM_MUSIC, 90)
            }.getOrNull() ?: return@post
            toneGen = tone
            tonePlaying = true
            val endAt = android.os.SystemClock.elapsedRealtime() + alertToneMs
            val tick = object : Runnable {
                override fun run() {
                    if (!tonePlaying) return
                    if (android.os.SystemClock.elapsedRealtime() >= endAt) {
                        tonePlaying = false
                        runCatching { tone.release() }
                        toneGen = null
                        return
                    }
                    runCatching { tone.startTone(android.media.ToneGenerator.TONE_PROP_BEEP, 180) }
                    handler.postDelayed(this, 420)
                }
            }
            handler.post(tick)
        }
    }

    /** 区域按钮三态文案（状态一目了然） */
    fun updateRegionMode(mode: com.local.quizassist.engine.RecognitionRegion.Mode) {
        handler.post {
            regionButton?.text = when (mode) {
                com.local.quizassist.engine.RecognitionRegion.Mode.OFF -> "区域:关"
                com.local.quizassist.engine.RecognitionRegion.Mode.EDIT -> "区域:调"
                com.local.quizassist.engine.RecognitionRegion.Mode.LOCK -> "区域:开"
            }
        }
    }

    /** 面板隐藏：立刻终止播放并释放音频资源 */
    private fun stopAlertTone() {
        handler.post {
            tonePlaying = false
            runCatching { toneGen?.release() }
            toneGen = null
        }
    }

    /** 暂停原因/状态说明可能较长（如候选题干列表），不能截太短 */
    fun updateStats(stats: QuizStats, message: String) {
        handler.post {
            statsText?.text = "${stats}\n${message.take(260)}"
        }
    }
}
