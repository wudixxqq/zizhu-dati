package com.local.quizassist.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.local.quizassist.R
import com.local.quizassist.engine.PanelLayout
import com.local.quizassist.engine.PanelMask
import com.local.quizassist.engine.PanelResize
import com.local.quizassist.engine.model.FlowState
import com.local.quizassist.engine.model.QuizStats

/**
 * M4 悬浮窗控制面板：开始 / 暂停 / 停止 / 实时状态。
 *
 * 合规：停止按钮即时生效（主循环每步检查标志）；答题仅由「开始」按钮手动触发（无自动开始）。
 * 定位：默认贴顶水平居中（TYPE_APPLICATION_OVERLAY 恒在最上层，不被其他窗口遮挡），可自由拖动。
 * 状态高亮：运行=开始绿 / 暂停=暂停黄 / 停止=停止红，由 FlowState 单一驱动（见 applyButtonHighlight）。
 *
 * 可缩放（2026-11-29；2026-12-02 顶部行改版）：
 * · 右下角标准对角线抓手（float_resize_handle），拖拽**同时**调整宽高，实时生效；
 * · 窗口尺寸由 wrap_content 改为**显式像素宽高**（抓手拖拽是尺寸的唯一来源）；
 * · 未接管时保持固定默认尺寸（横向最大可用 × 纵向 425px），拖过抓手后由用户接管；
 * · 按钮行与状态文字同排（顶部行），**永不换行**：空间不足压缩状态文字（weight=1 + ellipsize），
 *   宽度下限 300dp 由按钮行结构尺寸反推（见 PanelResize.MIN_WIDTH_DP）；
 * · 统计/提示区整宽铺开：统计行数按剩余高度自适应；提示区 ScrollView 兜底 → 内容永不截断/溢出；
 * · 抓手与顶部行的纵向净空由高度下限 150dp 保证（抓手顶边 118dp > 顶部行底边 40dp）。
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
        /** 关闭：收起悬浮窗并退出程序 */
        fun onClose()
    }

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val handler = Handler(Looper.getMainLooper())

    private var rootView: View? = null
    private var contentView: View? = null
    private var alertBox: View? = null
    private var alertInner: View? = null
    private var handleView: View? = null
    private var statusText: TextView? = null
    private var statsText: TextView? = null
    private var startButton: Button? = null
    private var pauseButton: Button? = null
    private var stopButton: Button? = null
    private var alertStem: TextView? = null
    private var alertAnswer: TextView? = null
    private var regionButton: Button? = null
    private var closeButton: Button? = null

    /** 三按钮主题默认着色（show 时捕获）——状态高亮撤销时精确还原，不硬编码样式 */
    private var defaultTintStart: android.content.res.ColorStateList? = null
    private var defaultTintPause: android.content.res.ColorStateList? = null
    private var defaultTintStop: android.content.res.ColorStateList? = null

    private var layoutParams: WindowManager.LayoutParams? = null

    /** 用户是否已手动调整过尺寸（手动调整后由用户完全接管尺寸） */
    private var userResized = false

    /**
     * 异常提示区的自然高度（px）。
     * 提示区内容较长，放进 ScrollView 里滚动；这里记录其完整高度，
     * 用于「统计区让位」的计算（提示区优先保证完整可读）。
     */
    private var alertNaturalHeight = 0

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
     * 首次布局后把面板放到**顶部居中**（2026-11-30 需求：默认屏幕最上方，不遮题目区），
     * 之后用户可自由拖动。
     */
    private val boundsRefresher = object : Runnable {
        override fun run() {
            // 默认尺寸/位置已在 show() 里按确定性像素规范设好（不依赖首次布局后的视图宽高），
            // 这里只需周期性重报面板边界供 OCR 遮罩使用。
            rootView?.let { reportBounds(it) }
            handler.postDelayed(this, 2000)
        }
    }

    /** 拖动基准点（增量式计算位移） */
    private var lastRawX = 0f
    private var lastRawY = 0f

    /** 当前是否处于暂停态（决定「开始」按钮执行启动还是继续） */
    @Volatile
    private var isPaused = false

    // ---------------- 尺寸调整（可缩放） ----------------

    /** 缩放拖拽起点（屏幕绝对坐标） */
    private var resizeStartRawX = 0f
    private var resizeStartRawY = 0f
    /** 缩放拖拽起点的窗口尺寸与位置 */
    private var resizeStartWidth = 0
    private var resizeStartHeight = 0
    private var resizeStartX = 0
    private var resizeStartY = 0

    fun show() {
        if (rootView != null) return
        val view = LayoutInflater.from(context).inflate(R.layout.view_floating_panel, null)
        rootView = view
        contentView = view.findViewById(R.id.float_content)
        alertBox = view.findViewById(R.id.float_alert)
        alertInner = view.findViewById(R.id.float_alert_inner)
        handleView = view.findViewById(R.id.float_resize_handle)
        statusText = view.findViewById(R.id.float_status)
        statsText = view.findViewById(R.id.float_stats)
        startButton = view.findViewById(R.id.float_start)
        pauseButton = view.findViewById(R.id.float_pause)
        stopButton = view.findViewById(R.id.float_stop)
        defaultTintStart = startButton?.backgroundTintList
        defaultTintPause = pauseButton?.backgroundTintList
        defaultTintStop = stopButton?.backgroundTintList
        alertStem = view.findViewById(R.id.float_alert_stem)
        alertAnswer = view.findViewById(R.id.float_alert_answer)
        regionButton = view.findViewById<Button>(R.id.float_region).apply {
            setOnClickListener { callbacks.onRegionToggle() }
        }
        closeButton = view.findViewById<Button>(R.id.float_close).apply {
            setOnClickListener { callbacks.onClose() }
        }
        updateRegionMode(com.local.quizassist.engine.RecognitionRegion.mode)

        val dm = context.resources.displayMetrics
        val margin = dp(PanelResize.SCREEN_MARGIN_DP)

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        // 默认尺寸规范（2026-11-30）：贴顶 y=0 无间隙、横向最大可用、纵向固定 425px。
        // 尺寸与内容测量解耦——修复「统计/提示文字变短 → 面板异常缩小」。
        val def = PanelResize.defaultSize(
            dm.widthPixels, dm.heightPixels, DEFAULT_HEIGHT_PX, margin, dp(PanelResize.MIN_HEIGHT_DP)
        )
        layoutParams = WindowManager.LayoutParams(
            def.width,
            def.height,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            // 必须用 TOP|START（绝对坐标）：原先用 BOTTOM|END 时 x/y 是「距右/下边缘的偏移」，
            // 却写入了屏幕绝对坐标 → 往左拖面板反而往右走（真机实测）。
            gravity = Gravity.TOP or Gravity.START
            x = def.x
            y = def.y
        }

        startButton?.setOnClickListener {
            // 暂停后两个按钮都显示「开始」：第一个按钮也必须执行「继续」。
            // （旧实现只看第二个按钮的文字，导致暂停后点第一个「开始」毫无反应——真机实测踩坑）
            if (isPaused) callbacks.onResume() else callbacks.onStart()
        }
        pauseButton?.setOnClickListener {
            if (isPaused) callbacks.onResume() else callbacks.onPause()
        }
        stopButton?.setOnClickListener {
            callbacks.onStop()
        }
        // 拖动：增量式跟随（dx/dy 累加），丢失个别 MOVE 事件也不会跳变
        view.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    lastRawX = event.rawX
                    lastRawY = event.rawY
                    false   // 不消费 DOWN，按钮仍可正常点击
                }
                MotionEvent.ACTION_MOVE -> {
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

        // 右下角抓手：拖拽同时调整宽高（消费 DOWN，避免与面板整体拖动冲突）
        handleView?.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    resizeStartRawX = event.rawX
                    resizeStartRawY = event.rawY
                    layoutParams?.let { lp ->
                        resizeStartWidth = lp.width
                        resizeStartHeight = lp.height
                        resizeStartX = lp.x
                        resizeStartY = lp.y
                    }
                    userResized = true   // 用户接管尺寸 → 不再按内容自动改变窗口尺寸
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    applyResize(
                        (event.rawX - resizeStartRawX).toInt(),
                        (event.rawY - resizeStartRawY).toInt()
                    )
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> true
                else -> false
            }
        }

        runCatching { windowManager.addView(view, layoutParams) }
            .onSuccess {
                // 布局完成后同步几何（post 出去，避免在布局过程中改动视图属性 → 二次布局死循环）
                view.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                    syncGeometryAsync()
                }
                // 布局完成后定时上报边界（OCR 面板遮罩用）
                handler.postDelayed(boundsRefresher, 300)
            }
            .onFailure { rootView = null }
    }

    /**
     * 布局完成后同步面板几何：
     * ① 统计行数按「窗口剩余高度」自适应（变高展示更多统计行，变矮则省略号收尾）；
     * ② 用户未接管时，窗口尺寸继续跟随内容（保留改造前 wrap_content 的观感）。
     *
     * 只在 handler 队列里执行（不在布局过程中直接调用），避免与布局互相触发。
     */
    private fun applyGeometry() {
        val v = rootView ?: return
        val lp = layoutParams ?: return
        val dm = context.resources.displayMetrics
        val margin = dp(PanelResize.SCREEN_MARGIN_DP)
        var changed = false

        if (!userResized) {
            // 未接管时保持默认规范尺寸（横向最大可用 × 纵向固定 425px）——与内容测量解耦，
            // 杜绝「文字变短 → 面板异常缩小」。defaultSize 是屏幕尺寸的确定函数，重算稳定不震荡。
            // **只校正尺寸，绝不碰 x/y**：位置归拖拽管，几何同步拉位置会毁掉用户拖放结果。
            val def = PanelResize.defaultSize(
                dm.widthPixels, dm.heightPixels, DEFAULT_HEIGHT_PX, margin, dp(PanelResize.MIN_HEIGHT_DP)
            )
            if (lp.width != def.width || lp.height != def.height) {
                lp.width = def.width
                lp.height = def.height
                changed = true
            }
        }

        // 统计行数自适应（只依赖窗口尺寸 + 顶部行/提示区高度，不依赖统计行自身 → 不会自激）
        val lines = adaptiveStatsLines(lp.width, lp.height)
        if (statsText?.maxLines != lines) {
            statsText?.maxLines = lines
            changed = true
        }

        if (changed) runCatching { windowManager.updateViewLayout(v, lp) }
        reportBounds(v)
    }

    /**
     * 拖拽调整尺寸：宽高同步实时变化，单档下限见 PanelResize。
     * 窗口整体始终留在屏幕内；用户接管后窗口不再随内容自动变化；
     * 提示区内容靠 ScrollView 滚动展示，绝不截断。
     */
    private fun applyResize(dx: Int, dy: Int) {
        val v = rootView ?: return
        val lp = layoutParams ?: return
        val dm = context.resources.displayMetrics
        val margin = dp(PanelResize.SCREEN_MARGIN_DP)
        val rect = PanelResize.resize(
            resizeStartX, resizeStartY, resizeStartWidth, resizeStartHeight,
            dx, dy,
            dp(PanelResize.MIN_WIDTH_DP), dp(PanelResize.MIN_HEIGHT_DP),
            dm.widthPixels - margin * 2, dm.heightPixels - margin * 2,
            dm.widthPixels, dm.heightPixels, margin
        )

        lp.x = rect.x
        lp.y = rect.y
        lp.width = rect.width
        lp.height = rect.height
        runCatching { windowManager.updateViewLayout(v, lp) }
        reportBounds(v)
    }

    // ---------------- 内部尺寸计算 ----------------

    /**
     * 顶部行高度（px）：状态文字行高与按钮行高（30dp）取大者。
     * 纯算术（不调用 View.measure，避免布局过程互相触发）。
     */
    private fun topRowHeight(): Int = maxOf(lineHeightOf(statusText), dp(TOP_ROW_BUTTON_HEIGHT_DP))

    /** 文本行高（px）：优先用 TextView 自身的 lineHeight，回退到 Paint 度量 */
    private fun lineHeightOf(tv: TextView?): Int {
        if (tv == null) return 0
        val lh = tv.lineHeight
        if (lh > 0) return lh
        val fm = tv.paint.fontMetricsInt
        return (fm.descent - fm.ascent + fm.leading).coerceAtLeast(1)
    }

    /**
     * 统计行数自适应：按窗口剩余高度算出能显示多少行。
     * 提示区优先保留（答案完整可读），剩余高度才给统计区。
     * 只依赖窗口尺寸 + 顶部行/提示区高度，**不依赖统计行自身高度** → 不会自激。
     */
    private fun adaptiveStatsLines(windowWidth: Int, windowHeight: Int): Int {
        val tv = statsText ?: return MIN_STATS_LINES
        val content = contentView ?: return MIN_STATS_LINES
        val lineHeight = lineHeightOf(tv)
        if (lineHeight <= 0) return MIN_STATS_LINES

        val inner = (windowHeight - content.paddingTop - content.paddingBottom).coerceAtLeast(0)
        val rowH = topRowHeight()
        val statsMargin = topMarginOf(statsText)
        val alertH = if (alertBox?.visibility == View.VISIBLE) {
            topMarginOf(alertBox) + alertNaturalHeight
        } else {
            0
        }
        return PanelLayout.statsLines(
            innerHeight = inner,
            statusHeight = rowH,
            statsMargin = statsMargin,
            alertHeight = alertH,
            lineHeight = lineHeight,
            minLines = MIN_STATS_LINES,
            maxLines = MAX_STATS_LINES
        )
    }

    private fun topMarginOf(view: View?): Int =
        (view?.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin ?: 0

    private fun dp(value: Float): Int =
        (value * context.resources.displayMetrics.density).toInt()

    /**
     * 按钮状态高亮（2026-11-30）：运行态→「开始」绿；暂停→「暂停」黄；停止→「停止」红。
     * 唯一事实来源是 FlowState（controller 的 setState 事件驱动），非点击事件本身——
     * 启动失败（如无障碍未连接）不会有状态事件，按钮不会误亮；
     * 每次全量重设三个按钮（非本次高亮者还原为 show 时捕获的默认着色），
     * 任意状态切换都不残留 → 无样式冲突。
     */
    private fun applyButtonHighlight(state: FlowState) {
        val running = state == FlowState.CAPTURING || state == FlowState.PARSING ||
            state == FlowState.MATCHING || state == FlowState.CLICKING || state == FlowState.TURNING
        startButton?.backgroundTintList = if (running) TINT_RUNNING else defaultTintStart
        pauseButton?.backgroundTintList = if (state == FlowState.PAUSED) TINT_PAUSED else defaultTintPause
        stopButton?.backgroundTintList = if (state == FlowState.STOPPED) TINT_STOPPED else defaultTintStop
    }

    fun hide() {
        handler.removeCallbacks(boundsRefresher)
        stopAlertTone()
        rootView?.let { runCatching { windowManager.removeView(it) } }
        rootView = null
        contentView = null
        alertBox = null
        alertInner = null
        handleView = null
        stopButton = null
        closeButton = null
        defaultTintStart = null
        defaultTintPause = null
        defaultTintStop = null
        userResized = false
        alertNaturalHeight = 0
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
            // 按钮状态高亮（运行=绿/暂停=黄/停止=红，唯一事实来源 FlowState）
            applyButtonHighlight(state)
            // 恢复运行（非暂停态）→ 异常提示区自动收起
            if (state != FlowState.PAUSED) {
                alertBox?.visibility = View.GONE
                alertNaturalHeight = 0
            }
            syncGeometryAsync()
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
            // 记录提示区自然高度：题干≤50字 + 全部答案的完整高度（用于统计区让位计算）
            alertNaturalHeight = measureAlertNaturalHeight()
            syncGeometryAsync()
        }
    }

    /**
     * 测量异常提示区的自然高度（题干 + 全部答案）。
     *
     * 用 Paint 逐行量高（不调用 View.measure）——测量会改写子视图的测量缓存，
     * 在布局过程中调用会与布局互相触发（死循环）。
     */
    private fun measureAlertNaturalHeight(): Int {
        val title = alertBox?.findViewById<TextView>(R.id.float_alert_title)
        var h = 0
        h += textHeightOf(title)
        h += textHeightOf(alertStem)
        h += textHeightOf(alertAnswer)
        // 橙色提示框的上下内边距（8dp×2）
        val box = alertBox?.findViewById<View>(R.id.float_alert_box)
        if (box != null) h += box.paddingTop + box.paddingBottom
        return h
    }

    /** 文本在自然宽度下的高度（按 Paint 行高累加） */
    private fun textHeightOf(tv: TextView?): Int {
        if (tv == null) return 0
        val text = tv.text?.toString().orEmpty()
        if (text.isEmpty()) return 0
        val lineHeight = lineHeightOf(tv)
        return text.split('\n').size * lineHeight
    }

    /** 面板几何同步（异步）：内容变化后重新计算尺寸（提示区展开/收起、统计文本变化） */
    private fun syncGeometryAsync() {
        handler.post {
            applyGeometry()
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
            syncGeometryAsync()
        }
    }

    /**
     * 运行态第二行 = 题干预览 + 答案预览。答案段用绿色（与异常提示区答案同色 #7CD97C），
     * 仅给「｜答案：…」这一段套色，题干/统计文字保持原色不变。
     */
    fun updateStatsWithAnswer(stats: QuizStats, stemPreview: String, answer: String) {
        handler.post {
            val head = "${stats}\n${AlertText.stem(stemPreview)}｜"
            val tail = "答案：${answer.take(60)}"
            val sb = android.text.SpannableString(head + tail)
            sb.setSpan(
                android.text.style.ForegroundColorSpan(ANSWER_GREEN),
                head.length, sb.length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            statsText?.text = sb
            syncGeometryAsync()
        }
    }

    companion object {
        /** 统计行数下限（与改造前的 maxLines=3 保持一致） */
        private const val MIN_STATS_LINES = 3

        /** 统计行数上限（防止超长统计把面板撑得过高） */
        private const val MAX_STATS_LINES = 12

        /** 顶部行按钮高度（dp）——与布局 XML 的 30dp 保持一致，统计行自适应按此预留 */
        private const val TOP_ROW_BUTTON_HEIGHT_DP = 30f

        /** 默认窗口高度（px，需求指定固定 425px）；横向宽度取屏幕最大可用值 */
        private const val DEFAULT_HEIGHT_PX = 425

        /** 状态高亮色：运行=绿 / 暂停=黄 / 停止=红（Material 500 系，深色底上对比充足） */
        val TINT_RUNNING: android.content.res.ColorStateList =
            android.content.res.ColorStateList.valueOf(android.graphics.Color.parseColor("#43A047"))
        val TINT_PAUSED: android.content.res.ColorStateList =
            android.content.res.ColorStateList.valueOf(android.graphics.Color.parseColor("#F9A825"))
        val TINT_STOPPED: android.content.res.ColorStateList =
            android.content.res.ColorStateList.valueOf(android.graphics.Color.parseColor("#E53935"))

        /** 运行态答案预览绿色（与异常提示区答案同色） */
        private val ANSWER_GREEN = android.graphics.Color.parseColor("#7CD97C")
    }
}
