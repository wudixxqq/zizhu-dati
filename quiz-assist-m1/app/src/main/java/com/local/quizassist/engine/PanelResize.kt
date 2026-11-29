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
 */
object PanelResize {

    /**
     * 最小宽度（dp）：按钮列 74dp + 列间距 10dp + 面板内边距 20dp = 104dp，
     * 再留 96dp 给文本列——低于此值右侧按钮列会被挤出屏幕，文本列也无法正常换行展示。
     */
    const val MIN_WIDTH_DP = 200f

    /**
     * 最小高度（dp）：按钮列 4 个按钮（34dp + 4dp 间距 = 148dp）+ 抓手留白 32dp + 面板内边距 20dp。
     * 低于此值按钮列会被截断，控制功能不可用。
     */
    const val MIN_HEIGHT_DP = 190f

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
     * - 尺寸随手指位移 1:1 变化（宽高同步实时调整）；
     * - 尺寸不小于 [minWidth]/[minHeight]，不超过 [maxWidth]/[maxHeight]；
     * - 左上角锚定（拖右下角＝右下角跟手变大），触到屏幕边缘时整体回移，
     *   保证面板完整可见（手柄不会被挤出屏幕）。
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
