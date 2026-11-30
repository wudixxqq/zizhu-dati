package com.local.quizassist.engine

/**
 * 悬浮窗尺寸调整的纯计算（可 JVM 单测）。
 *
 * 面板尺寸有两个来源：
 * ① 用户拖拽右下角手柄给出的**目标尺寸**（显式像素宽高）；
 * ② **内容自然高度**（状态行 / 统计行 / 异常提示区实际占位）。
 *
 * 最终高度取二者较大值——高度永远不小于内容，否则文字会被裁掉（内容溢出）。
 * 宽度固定为用户目标宽度，文本在列宽内自动换行（不横向溢出）。
 *
 * 两档最小尺寸（2026-11-29 持续缩小改造；2026-11-30 加入「关闭」按钮后 5 个重算）：
 * · **竖排档**（按钮 1×5）：宽下限 156dp（含文本列保底 48dp）、高下限 228dp；
 * · **网格档**（按钮 2×3）：宽下限 234dp（同样含文本列保底）、高下限 152dp——高度要低于 228dp 时，
 *   只要宽度达标（或起点宽度已达标）按钮自动改排 2×3，可继续缩到 152dp；
 * · 无跳变：任何路径触到另一档门槛时该维度「停住」，尺寸只停不跳（判据见 [resize]）；
 *   任何时刻五个按钮都完整可见可点——这是两档下限的数学依据（见常量注释）。
 */
object PanelResize {

    /**
     * 竖排档最小宽度（dp）：文本列保底 48dp（float_info 的 minWidth，状态/统计/提示文字至少
     * 每行 3~4 个汉字）+ 按钮列实测 78dp（74 + marginEnd 4）+ 列间距 10dp + 内边距 20dp = 156dp。
     * 真机教训（2026-11-29）：曾取 104dp（只放按钮列），Robolectric 实测 info 宽=0，
     * 状态/统计/提示文字**整列消失**——宽度下限必须为文本列保留可视宽度。
     */
    const val MIN_WIDTH_DP = 156f

    /**
     * 竖排档最小高度（dp）：上内边距 10 + 5 个按钮竖排（5×34 + 4×4 = 186）+ 抓手净空 32 = 228。
     * （2026-11-30 新增「关闭」按钮：4→5 个，下限联动重算）
     * 抓手贴窗口右下角（32×32），按钮列顶对齐——高 ≥228 时按钮底(196) ≤ 抓手顶(h−32)，永不相交。
     * 同时是网格档的**切换阈值**：高度低于此值且宽度达标 → 按钮自动改排 2×3。
     */
    const val MIN_HEIGHT_DP = 228f

    /**
     * 网格档最小宽度（dp）：文本列保底 48dp + 2×3 网格实测 156dp（2×(74+4)）
     * + 列间距 10dp + 内边距 20dp = 234dp。
     * 真机教训（2026-11-29）：曾取 186dp（只放网格），实测 info 宽又归 0——
     * 与竖排档同一条铁律：**任何档的宽下限都要为文本列保留 48dp**。
     */
    const val GRID_MIN_WIDTH_DP = 234f

    /** 网格档最小高度（dp，2×3 三行）：3×34 + 行间距 4×2 + 上内边距 10 + 抓手净空 32 = 152 */
    const val GRID_MIN_HEIGHT_DP = 152f

    /** 面板与屏幕边缘的最小间距（dp） */
    const val SCREEN_MARGIN_DP = 8f

    /** 调整后的窗口矩形（屏幕绝对坐标） */
    data class Rect(val x: Int, val y: Int, val width: Int, val height: Int)

    /** 目标尺寸钳制到 [min, max]（max < min 时取 min，避免非法区间抛异常） */
    fun clampSize(target: Int, min: Int, max: Int): Int =
        if (max < min) min else target.coerceIn(min, max)

    /**
     * 按钮区是否应采用 2×2 网格排布：宽度达标且高度低于竖排档下限。
     * 与 [resize] 的档位判据一致——钳制结果与排布档位永不矛盾。
     */
    fun useGrid(width: Int, height: Int, gridMinWidth: Int, columnMinHeight: Int): Boolean =
        width >= gridMinWidth && height < columnMinHeight

    /**
     * 拖拽右下角手柄后的新矩形。
     *
     * - 尺寸随手指位移 1:1 变化（宽高同步实时调整）；
     * - 两档下限：竖排 [minWidth]×[minHeight]；网格 [gridMinWidth]×[gridMinHeight]；
     * - 档位判据（目标高度低于竖排下限，且目标宽度或**起点宽度**达标——起点已够宽时
     *   单纯下拖也能进网格）；
     * - 无跳变保证：网格阶段继续收窄 → 宽度停在门槛（不弹高度）；竖排阶段下拖不够宽 →
     *   高度停在 190（不弹宽度）。任何拖拽路径都只「停」不「跳」；
     * - 不超过 [maxWidth]/[maxHeight]，触到屏幕边缘时整体回移，保证面板完整可见。
     */
    fun resize(
        startX: Int,
        startY: Int,
        startWidth: Int,
        startHeight: Int,
        dx: Int,
        dy: Int,
        minWidth: Int,
        minHeight: Int,
        gridMinWidth: Int,
        gridMinHeight: Int,
        maxWidth: Int,
        maxHeight: Int,
        screenWidth: Int,
        screenHeight: Int,
        margin: Int
    ): Rect {
        val wReq = startWidth + dx
        val hReq = startHeight + dy
        val grid = hReq < minHeight && (wReq >= gridMinWidth || startWidth >= gridMinWidth)
        val w = clampSize(wReq, if (grid) maxOf(minWidth, gridMinWidth) else minWidth, maxWidth)
        val h = clampSize(hReq, if (grid) gridMinHeight else minHeight, maxHeight)
        val x = startX.coerceIn(0, (screenWidth - margin - w).coerceAtLeast(0))
        val y = startY.coerceIn(0, (screenHeight - margin - h).coerceAtLeast(0))
        return Rect(x, y, w, h)
    }

    /**
     * 悬浮窗默认尺寸规范（2026-11-30 需求）：
     * · **贴顶**：y = 0，Y 轴起点无任何间隙（overlay 层级高于状态栏，不会被遮）；
     * · **横向最大可用**：宽 = 屏宽 − 2×边距，x = 边距；
     * · **纵向固定**：高 = [fixedHeightPx]（当前规范 425px）——不再由内容测量决定，
     *   修复「内容短时面板异常缩小」问题（旧实现按 naturalSize 内容驱动，统计/提示文字
     *   一变短面板就跟着缩）。
     * 高度下限钳到网格档最小像素高（保证任何密度下 2×3 按钮不被裁），
     * 上限钳到屏内（y=0 起最多到屏底边距）。
     */
    fun defaultSize(
        screenWidth: Int,
        screenHeight: Int,
        fixedHeightPx: Int,
        margin: Int,
        gridMinHeightPx: Int
    ): Rect {
        val w = (screenWidth - margin * 2).coerceAtLeast(1)
        val maxH = (screenHeight - margin).coerceAtLeast(1)
        val h = fixedHeightPx.coerceAtLeast(gridMinHeightPx).coerceAtMost(maxH)
        return Rect(margin, 0, w, h)
    }

    /**
     * 实际窗口高度 = 用户目标高度 与 内容自然高度 的较大者，再钳制到合法区间。
     * 保证内容永不被裁剪（不出现文字截断/溢出）。
     */
    fun effectiveHeight(
        userHeight: Int,
        contentHeight: Int,
        minHeight: Int,
        maxHeight: Int
    ): Int = clampSize(maxOf(userHeight, contentHeight), minHeight, maxHeight)
}
