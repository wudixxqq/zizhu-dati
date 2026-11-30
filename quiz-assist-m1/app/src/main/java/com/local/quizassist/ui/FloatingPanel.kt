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
 * 可缩放（2026-11-29）：
 * · 右下角标准对角线抓手（float_resize_handle），拖拽**同时**调整宽高，实时生效；
 * · 窗口尺寸由 wrap_content 改为**显式像素宽高**（抓手拖拽是尺寸的唯一来源）；
 * · 用户未接管时尺寸跟随内容（保留改造前观感），拖过抓手后完全由用户接管；
 * · 内部自适应：左列 width=0dp+weight=1 跟随窗口宽度换行（变窄换行、变宽铺开）；
 *   统计行数按剩余高度自适应；提示区 ScrollView 兜底 → 内容永不截断/溢出；
 * · 按钮区两档排布（持续缩小）：竖排 1×4 为默认；高度拖过竖排下限（190dp）且宽度
 *   ≥234dp 时自动改排 2×2 网格，可继续缩到 234×118dp——任何尺寸下四个按钮完整可点；
 * · 文本列保底 48dp（宽下限 竖排 156dp / 网格 234dp 均含此预留），底部不再预留整宽抓手条带
 *   ——抓手与两列横向不相交，纵向由高度下限净空保证。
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
    private var contentView: View? = null
    private var buttonsView: View? = null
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

    /** 按钮列自然高度（px）：首次显示时测一次并缓存（布局外测量，不干扰布局） */
    private var buttonsNaturalHeight = 0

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
            rootView?.let { v ->
                if (!positioned) {
                    positioned = true
                    layoutParams?.let { lp ->
                        val dm = context.resources.displayMetrics
                        val margin = dp(PanelResize.SCREEN_MARGIN_DP)
                        val pos = PanelResize.initialPosition(
                            dm.widthPixels, dm.heightPixels, v.width, v.height, statusBarPx(), margin
                        )
                        lp.x = pos.x
                        lp.y = pos.y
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
        appliedButtonCols = 1   // 新视图 = 新 GridLayout（XML columnCount=1），守卫状态同步复位
        contentView = view.findViewById(R.id.float_content)
        buttonsView = view.findViewById(R.id.float_buttons)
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
        updateRegionMode(com.local.quizassist.engine.RecognitionRegion.mode)

        val dm = context.resources.displayMetrics
        val margin = dp(PanelResize.SCREEN_MARGIN_DP)
        val maxWidth = dm.widthPixels - margin * 2
        val maxHeight = dm.heightPixels - margin * 2

        // 初始尺寸：按内容自然尺寸（等价改造前 wrap_content 面板），显式像素宽高
        val natural = naturalSize()
        val initialWidth = PanelResize.clampSize(natural.width, dp(PanelResize.MIN_WIDTH_DP), maxWidth)
        val initialHeight = PanelResize.clampSize(natural.height, dp(PanelResize.MIN_HEIGHT_DP), maxHeight)

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        // 默认贴顶居中（2026-11-30）：状态栏下缘起，任何分辨率下不越界
        val init = PanelResize.initialPosition(
            dm.widthPixels, dm.heightPixels, initialWidth, initialHeight, statusBarPx(), margin
        )
        layoutParams = WindowManager.LayoutParams(
            init.width,
            init.height,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            // 必须用 TOP|START（绝对坐标）：原先用 BOTTOM|END 时 x/y 是「距右/下边缘的偏移」，
            // 却写入了屏幕绝对坐标 → 往左拖面板反而往右走（真机实测）。
            gravity = Gravity.TOP or Gravity.START
            x = init.x
            y = init.y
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
            // 内容驱动：尺寸跟随内容（与改造前 wrap_content 一致）
            val natural = naturalSize()
            val targetW = PanelResize.clampSize(
                natural.width, dp(PanelResize.MIN_WIDTH_DP), dm.widthPixels - margin * 2
            )
            val targetH = PanelResize.clampSize(
                natural.height, dp(PanelResize.MIN_HEIGHT_DP), dm.heightPixels - margin * 2
            )
            if (targetW != lp.width || targetH != lp.height) {
                lp.width = targetW
                lp.height = targetH
                changed = true
            }
        }

        // 统计行数自适应（只依赖窗口尺寸 + 状态行/提示区高度，不依赖统计行自身 → 不会自激）
        val lines = adaptiveStatsLines(lp.width, lp.height)
        if (statsText?.maxLines != lines) {
            statsText?.maxLines = lines
            changed = true
        }

        // 按钮排布档位同步（内容驱动路径恒为竖排；此处兜底覆盖任何尺寸来源）
        applyButtonMode(lp.width, lp.height)

        if (changed) runCatching { windowManager.updateViewLayout(v, lp) }
        reportBounds(v)
    }

    /**
     * 拖拽调整尺寸：宽高同步实时变化，高度下限按宽度分档（见 PanelResize 注释）。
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
            dp(PanelResize.GRID_MIN_WIDTH_DP), dp(PanelResize.GRID_MIN_HEIGHT_DP),
            dm.widthPixels - margin * 2, dm.heightPixels - margin * 2,
            dm.widthPixels, dm.heightPixels, margin
        )

        lp.x = rect.x
        lp.y = rect.y
        lp.width = rect.width
        lp.height = rect.height
        applyButtonMode(rect.width, rect.height)
        runCatching { windowManager.updateViewLayout(v, lp) }
        reportBounds(v)
    }

    /**
     * 按钮排布档位：高度低于竖排下限且宽度够放 2×2 网格 → columnCount=2，否则竖排 1 列。
     * 判据与 PanelResize.minHeightFor 一致（宽度），钳制结果与档位永不矛盾。
     * 只在 handler 队列（布局外）调用，columnCount 变化触发的重布局不会再回调到这里自激。
     */
    private fun applyButtonMode(width: Int, height: Int) {
        val grid = buttonsView as? android.widget.GridLayout ?: return
        val cols = if (PanelResize.useGrid(width, height, dp(PanelResize.GRID_MIN_WIDTH_DP), dp(PanelResize.MIN_HEIGHT_DP))) 2 else 1
        setGridColumns(grid, cols)
    }

    /**
     * 安全切换按钮排布档位（真机崩溃回归 2026-11-29 20:12）。
     *
     * GridLayout 布局时会把自动分配的行列下标**写回**子 View 的 LayoutParams：
     * 2×2 态下「暂停/区域」列下标=1，此时把 columnCount 从 2 调回 1 会触发框架校验
     * 「columnCount must be >= 子视图最大列下标」→ IllegalArgumentException 主线程崩溃
     * （网格态拖回高面板必现；重置 spec 为 UNDEFINED 再改列数在部分 ROM 上仍会被
     * validate() 按旧列数回写，不可靠）。
     *
     * 确定性方案：**列数只增不减**（首次进网格时 1→2 一次，之后不再改），
     * 档位切换完全通过显式重写每个子 View 的 rowSpec/columnSpec 实现——
     * 竖排 = 全部列 0、行 0..3；网格 = 行 i/2、列 i%2。显式 spec 不会被自动分配回写覆盖。
     */
    /** 已应用的按钮排布列数（档位守卫：无变化绝不触碰 layoutParams，
     *  否则 布局→setGridColumns→requestLayout→布局 无限循环——真机/Robolectric 均实锤卡死） */
    private var appliedButtonCols = 1

    internal fun setGridColumns(grid: android.widget.GridLayout, cols: Int) {
        if (appliedButtonCols == cols && (cols == 1 || grid.columnCount >= 2)) return
        // 先提列数再写 spec：columnCount 1→2 校验恒安全（旧 spec 列下标 ≤0），
        // 反过来先写列下标 1 的 spec 会被 onSetLayoutParams 按旧列数 1 当场拒绝（真机崩溃回归 20:12 同源校验）
        if (cols == 2 && grid.columnCount < 2) grid.columnCount = 2   // 只增不减
        val n = grid.childCount
        for (i in 0 until n) {
            val child = grid.getChildAt(i)
            val lp = child.layoutParams as? android.widget.GridLayout.LayoutParams ?: continue
            if (cols == 2) {
                lp.rowSpec = android.widget.GridLayout.spec(i / 2)
                lp.columnSpec = android.widget.GridLayout.spec(i % 2)
            } else {
                lp.rowSpec = android.widget.GridLayout.spec(i)
                lp.columnSpec = android.widget.GridLayout.spec(0)
            }
            child.layoutParams = lp   // 触发 requestLayout，重排到新档位
        }
        appliedButtonCols = cols
    }

    // ---------------- 内部尺寸计算 ----------------

    /** 内容自然尺寸（改造前 wrap_content 面板的等价物） */
    private data class NaturalSize(val width: Int, val height: Int)

    /**
     * 内容自然尺寸（纯计算，不触碰任何视图属性）。
     *
     * · 宽度：文本按 Paint 量出的自然宽度取最大（上限 = 屏宽 - 按钮区 - 间距），
     *   加按钮列与间距、内边距；
     * · 高度：状态行 + 统计行（按最小行数计，与统计行自适应解耦）+ 提示区自然高度，
     *   与按钮列高度取大者，再加上下内边距。
     *
     * 刻意**不使用 View.measure()**：那会改写子视图的测量缓存，
     * 在布局过程中调用会与布局互相触发（死循环）。
     */
    private fun naturalSize(): NaturalSize {
        val content = contentView ?: return NaturalSize(dp(240f), dp(190f))
        val capPx = textCapPx()

        var infoWidth = 0
        listOf(statusText, statsText).forEach { tv ->
            infoWidth = maxOf(infoWidth, naturalTextWidth(tv, capPx))
        }
        if (alertBox?.visibility == View.VISIBLE) {
            listOf(alertStem, alertAnswer).forEach { tv ->
                infoWidth = maxOf(infoWidth, naturalTextWidth(tv, capPx))
            }
        }
        val statusH = lineHeightOf(statusText)
        val statsH = MIN_STATS_LINES * lineHeightOf(statsText)
        val infoH = PanelLayout.contentHeight(
            statusHeight = statusH,
            statsHeight = statsH,
            statsMargin = topMarginOf(statsText),
            alertHeight = alertNaturalHeight,
            alertMargin = if (alertBox?.visibility == View.VISIBLE) topMarginOf(alertBox) else 0,
            paddingTop = 0,
            paddingBottom = 0
        )
        val buttonsH = buttonsColumnHeight()
        val width = PanelLayout.naturalWidth(
            infoWidth = infoWidth,
            buttonsWidth = BUTTONS_WIDTH_DP.let { dp(it) },
            gap = leftMarginOf(buttonsView),
            paddingLeft = content.paddingLeft,
            paddingRight = content.paddingRight
        )
        val height = PanelLayout.naturalHeight(
            infoHeight = infoH,
            buttonsHeight = buttonsH,
            paddingTop = content.paddingTop,
            paddingBottom = content.paddingBottom
        )
        return NaturalSize(width, height)
    }

    /** 文本的自然宽度（按行拆分取最长行，上限 capPx）——用 Paint 量，不触碰视图 */
    private fun naturalTextWidth(tv: TextView?, capPx: Int): Int {
        if (tv == null) return 0
        val text = tv.text?.toString().orEmpty()
        if (text.isEmpty()) return 0
        var widest = 0f
        text.split('\n').forEach { line ->
            widest = maxOf(widest, tv.paint.measureText(line))
        }
        return widest.toInt().coerceAtMost(capPx)
    }

    /** 按钮列自然高度（4 个按钮 + 间距）：首次显示时测一次并缓存 */
    private fun buttonsColumnHeight(): Int {
        if (buttonsNaturalHeight > 0) return buttonsNaturalHeight
        val buttons = buttonsView ?: return 0
        buttons.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        buttonsNaturalHeight = buttons.measuredHeight
        return buttonsNaturalHeight
    }

    /** 文本宽度上限：屏宽 - 按钮区 - 间距（与改造前 runtime maxWidth 规则一致） */
    private fun textCapPx(): Int {
        val dm = context.resources.displayMetrics
        return ((dm.widthPixels / dm.density - 140f).coerceAtLeast(100f) * dm.density).toInt()
    }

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
     * 只依赖窗口尺寸 + 状态行/提示区高度，**不依赖统计行自身高度** → 不会自激。
     */
    private fun adaptiveStatsLines(windowWidth: Int, windowHeight: Int): Int {
        val tv = statsText ?: return MIN_STATS_LINES
        val content = contentView ?: return MIN_STATS_LINES
        val lineHeight = lineHeightOf(tv)
        if (lineHeight <= 0) return MIN_STATS_LINES

        val inner = (windowHeight - content.paddingTop - content.paddingBottom).coerceAtLeast(0)
        val statusH = lineHeightOf(statusText)
        val statsMargin = topMarginOf(statsText)
        val alertH = if (alertBox?.visibility == View.VISIBLE) {
            topMarginOf(alertBox) + alertNaturalHeight
        } else {
            0
        }
        return PanelLayout.statsLines(
            innerHeight = inner,
            statusHeight = statusH,
            statsMargin = statsMargin,
            alertHeight = alertH,
            lineHeight = lineHeight,
            minLines = MIN_STATS_LINES,
            maxLines = MAX_STATS_LINES
        )
    }

    private fun leftMarginOf(view: View?): Int =
        (view?.layoutParams as? ViewGroup.MarginLayoutParams)?.leftMargin ?: 0

    private fun topMarginOf(view: View?): Int =
        (view?.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin ?: 0

    private fun dp(value: Float): Int =
        (value * context.resources.displayMetrics.density).toInt()

    /** 状态栏高度（px）：贴顶定位的纵向基准，取不到时回退 24dp */
    private fun statusBarPx(): Int {
        val id = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        val px = if (id > 0) runCatching { context.resources.getDimensionPixelSize(id) }.getOrDefault(0) else 0
        return px.takeIf { it > 0 } ?: dp(24f)
    }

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
        buttonsView = null
        alertBox = null
        alertInner = null
        handleView = null
        stopButton = null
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

    companion object {
        /** 统计行数下限（与改造前的 maxLines=3 保持一致） */
        private const val MIN_STATS_LINES = 3

        /** 统计行数上限（防止超长统计把面板撑得过高） */
        private const val MAX_STATS_LINES = 12

        /** 按钮列宽度（dp）——布局里固定 74dp */
        private const val BUTTONS_WIDTH_DP = 74f

        /** 状态高亮色：运行=绿 / 暂停=黄 / 停止=红（Material 500 系，深色底上对比充足） */
        val TINT_RUNNING: android.content.res.ColorStateList =
            android.content.res.ColorStateList.valueOf(android.graphics.Color.parseColor("#43A047"))
        val TINT_PAUSED: android.content.res.ColorStateList =
            android.content.res.ColorStateList.valueOf(android.graphics.Color.parseColor("#F9A825"))
        val TINT_STOPPED: android.content.res.ColorStateList =
            android.content.res.ColorStateList.valueOf(android.graphics.Color.parseColor("#E53935"))
    }
}
