package com.local.quizassist.engine

/**
 * 悬浮窗内部布局的纯计算（可 JVM 单测）。
 *
 * 悬浮窗窗口尺寸改为**显式像素宽高**（用户拖右下角抓手调整）后，
 * 内部元素的排布需要跟着尺寸走，否则会出现文字溢出/截断/布局错乱。
 * 本对象把这段算术抽出来，便于在没有真机的环境下回归验证。
 *
 * 布局契约（见 res/layout/view_floating_panel.xml）：
 * · 左列 width=0dp + weight=1 → 宽度 = 窗口宽 - 内边距 - 按钮列 - 列间距；
 * · 文本列被容器约束在列宽内 → 变窄自动换行、变宽自然铺开（不横向溢出）；
 * · 统计区 maxLines 按可用高度自适应 → 窗口变高展示更多统计行；
 * · 异常提示区 ScrollView 兜底 → 答案永不截断。
 */
object PanelLayout {

    /**
     * 左列（文本列）可用宽度。
     * 至少留 [minInfoWidth]，否则窗口被拖得太窄时文本列会被压成一条线。
     */
    fun infoAvailableWidth(
        windowWidth: Int,
        paddingLeft: Int,
        paddingRight: Int,
        buttonsWidth: Int,
        gap: Int,
        minInfoWidth: Int
    ): Int {
        val avail = windowWidth - paddingLeft - paddingRight - buttonsWidth - gap
        return avail.coerceAtLeast(minInfoWidth)
    }

    /**
     * 统计区可显示行数（自适应窗口高度）。
     *
     * 高度分配优先级：状态行（必须完整可见） > 异常提示区（答案要完整可读） > 统计区（可省略）。
     * 统计区最少 [minLines] 行（与改造前 maxLines=3 一致），最多 [maxLines] 行（避免面板过高）。
     */
    fun statsLines(
        innerHeight: Int,
        statusHeight: Int,
        statsMargin: Int,
        alertHeight: Int,
        lineHeight: Int,
        minLines: Int,
        maxLines: Int
    ): Int {
        if (lineHeight <= 0) return minLines
        // 异常提示区优先保留，但必须给统计区留出 minLines 行，否则统计区会被压没
        val alertReserve = minOf(
            alertHeight,
            (innerHeight - statusHeight - statsMargin - minLines * lineHeight).coerceAtLeast(0)
        )
        val budget = innerHeight - statusHeight - statsMargin - alertReserve
        return (budget / lineHeight).coerceIn(minLines, maxLines)
    }

    /** 内容自然宽度：文本列自然宽 + 列间距 + 按钮列 + 左右内边距 */
    fun naturalWidth(
        infoWidth: Int,
        buttonsWidth: Int,
        gap: Int,
        paddingLeft: Int,
        paddingRight: Int
    ): Int = paddingLeft + infoWidth + gap + buttonsWidth + paddingRight

    /** 内容自然高度：文本列与按钮列取较高者 + 上下内边距 */
    fun naturalHeight(
        infoHeight: Int,
        buttonsHeight: Int,
        paddingTop: Int,
        paddingBottom: Int
    ): Int = paddingTop + maxOf(infoHeight, buttonsHeight) + paddingBottom

    /**
     * 内容所需高度（用户已接管尺寸时作为下限，内容永不被裁剪）。
     *
     * 组成：状态行 + 统计行（下限按 [minStatsLines] 行计）+ 异常提示区（可见时）。
     */
    fun contentHeight(
        statusHeight: Int,
        statsHeight: Int,
        statsMargin: Int,
        alertHeight: Int,
        alertMargin: Int,
        paddingTop: Int,
        paddingBottom: Int
    ): Int = paddingTop +
            statusHeight +
            statsMargin +
            statsHeight +
            alertMargin +
            alertHeight +
            paddingBottom
}
