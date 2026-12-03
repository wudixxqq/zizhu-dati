package com.local.quizassist.engine

/**
 * 悬浮窗尺寸调整的纯计算（可 JVM 单测）。
 *
 * 面板尺寸有两个来源：
 * ① 用户拖拽右下角手柄给出的**目标尺寸**（显式像素宽高）；
 * ② **内容自然高度**（顶部行 / 统计行 / 异常提示区实际占位）。
 *
 * 最终高度取二者较大值——高度永远不小于内容，否则文字会被裁掉（内容溢出）。
 * 宽度固定为用户目标宽度，统计/提示文本在窗口宽度内自动换行（不横向溢出）。
 *
 * 单档最小尺寸（2026-12-02 顶部行改版）：按钮行与状态文字同排且**绝不换行**，
 * 宽度下限即按钮行的结构下限（见 [MIN_WIDTH_DP] 推导）；不再有竖排/网格两档，
 * 档位切换逻辑（原 useGrid / columnCount）已随布局移除。
 */
object PanelResize {

    /**
     * 最小宽度（dp）：状态文字保底 48dp + 间距 6dp + 按钮行 226dp
     * （40×4 + 区域 54 + 间距 3×4）+ 内边距 20dp = 300dp。
     * 铁律不变（真机教训 2026-11-29）：宽下限必须为状态文字保留可视宽度；
     * 同时按钮行在任何合法宽度下完整放下、绝不换行——两者由同一常量保证。
     */
    const val MIN_WIDTH_DP = 300f

    /**
     * 最小高度（dp）：上内边距 10 + 顶部行 30 + 统计区（4 + 3 行 ≈ 49）
     * + 提示区最小占位（6 + 20）+ 下内边距 10 ≈ 125，取整 150——
     * 且保证右下角抓手（32dp）顶边（150−32=118）低于顶部行底边（40），永不相交。
     */
    const val MIN_HEIGHT_DP = 150f

    /** 面板与屏幕边缘的最小间距（dp） */
    const val SCREEN_MARGIN_DP = 8f

    /** 调整后的窗口矩形（屏幕绝对坐标） */
    data class Rect(val x: Int, val y: Int, val width: Int, val height: Int)

    /** 目标尺寸钳制到 [min, max]（max < min 时取 min，避免非法区间抛异常） */
    fun clampSize(target: Int, min: Int, max: Int): Int =
        if (max < min) min else target.coerceIn(min, max)

    /**
     * 拖拽右下角手柄后的新矩形。
     *
     - 尺寸随手指位移 1:1 变化（宽高同步实时调整）；
     - 单档下限 [minWidth]×[minHeight]：任何维度拖到下限即「停住」，只停不跳；
     - 不超过 [maxWidth]/[maxHeight]，触到屏幕边缘时整体回移，保证面板完整可见。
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
        maxWidth: Int,
        maxHeight: Int,
        screenWidth: Int,
        screenHeight: Int,
        margin: Int
    ): Rect {
        val w = clampSize(startWidth + dx, minWidth, maxWidth)
        val h = clampSize(startHeight + dy, minHeight, maxHeight)
        val x = startX.coerceIn(0, (screenWidth - margin - w).coerceAtLeast(0))
        val y = startY.coerceIn(0, (screenHeight - margin - h).coerceAtLeast(0))
        return Rect(x, y, w, h)
    }

    /**
     * 悬浮窗默认尺寸规范（2026-11-30 需求，2026-12-02 顶部行改版沿用）：
     * · **贴顶**：y = 0，Y 轴起点无任何间隙（overlay 层级高于状态栏，不会被遮）；
     * · **横向最大可用**：宽 = 屏宽 − 2×边距，x = 边距；
     * · **纵向固定**：高 = [fixedHeightPx]（当前规范 425px）——不再由内容测量决定，
     *   修复「内容短时面板异常缩小」问题。
     * 高度下限钳到最小内容高（保证任何密度下顶部行+统计区不被裁），
     * 上限钳到屏内（y=0 起最多到屏底边距）。
     */
    fun defaultSize(
        screenWidth: Int,
        screenHeight: Int,
        fixedHeightPx: Int,
        margin: Int,
        minHeightPx: Int
    ): Rect {
        val w = (screenWidth - margin * 2).coerceAtLeast(1)
        val maxH = (screenHeight - margin).coerceAtLeast(1)
        val h = fixedHeightPx.coerceAtLeast(minHeightPx).coerceAtMost(maxH)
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
