package com.local.quizassist.engine

/**
 * 手动识别区域（屏幕像素坐标）。三态：
 * OFF = 全屏自动识别（原行为）；EDIT = 悬浮层编辑中（拖拽/缩放，所见即所得）；
 * LOCK = 已确认，仅识别矩形框内的题干与答案，框外内容忽略。
 *
 * EDIT 与 LOCK 都按当前矩形裁剪识别；矩形边界由 [clampRect] 保证
 * 始终落在屏幕内且不小于 [minSizePx]。
 */
object RecognitionRegion {

    enum class Mode { OFF, EDIT, LOCK }

    /** 区域最小边长（px）：再小题干/选项必然不完整，禁止 */
    const val minSizePx = 120

    /** 默认区域 Y 轴起点（px，2026-11-30 规范）：固定 500，终点取屏幕最底部 */
    const val defaultTopPx = 500

    @Volatile
    var mode: Mode = Mode.OFF
        private set

    @Volatile
    var rect: PanelMask.RectI = PanelMask.RectI(0, 0, 0, 0)
        private set

    fun isActive(): Boolean = mode != Mode.OFF

    /**
     * 进入编辑态；首次进入给默认区域（2026-11-30 规范）：
     * X 轴覆盖全屏（0 ~ 屏宽最大值），Y 轴从 [defaultTopPx]=500px 起、终点到屏幕最底部。
     */
    fun beginEdit(screenW: Int, screenH: Int) {
        if (rect.right <= rect.left || rect.bottom <= rect.top) {
            rect = clampRect(
                0, defaultTopPx,
                screenW, (screenH - defaultTopPx).coerceAtLeast(1),
                screenW, screenH
            )
        }
        mode = Mode.EDIT
    }

    fun lock() { if (mode == Mode.EDIT) mode = Mode.LOCK }

    fun clear() { mode = Mode.OFF }

    fun setRect(r: PanelMask.RectI) { if (isActive()) rect = r }

    /**
     * 把 (l,t,w,h) 钳制进屏幕范围并保证最小尺寸。
     * 返回的矩形：0 ≤ left < right ≤ screenW，0 ≤ top < bottom ≤ screenH，
     * 宽高均 ≥ minSizePx（屏幕本身不足时取全屏）。
     */
    fun clampRect(l: Int, t: Int, w: Int, h: Int, screenW: Int, screenH: Int): PanelMask.RectI {
        val maxW = minOf(w, screenW).coerceAtLeast(minSizePx.coerceAtMost(screenW))
        val maxH = minOf(h, screenH).coerceAtLeast(minSizePx.coerceAtMost(screenH))
        var left = l.coerceIn(0, (screenW - maxW).coerceAtLeast(0))
        var top = t.coerceIn(0, (screenH - maxH).coerceAtLeast(0))
        var right = (left + maxW).coerceAtMost(screenW)
        var bottom = (top + maxH).coerceAtMost(screenH)
        // 右/下越界回推左/上，保证尺寸不缩水
        if (right - left < maxW) left = (right - maxW).coerceAtLeast(0)
        if (bottom - top < maxH) top = (bottom - maxH).coerceAtLeast(0)
        return PanelMask.RectI(left, top, right, bottom)
    }
}
