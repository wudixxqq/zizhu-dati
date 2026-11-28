package com.local.quizassist.engine

/**
 * 选项选中状态检测（纯 Kotlin，可 JVM 单测）。
 *
 * 依据（真机截图实测，1080×2460）：
 * - 小程序单选/多选控件**选中**时左侧圆圈变为蓝色实心，主色 #0075FF，
 *   单个控件的蓝色像素约 1200 个；
 * - **未选中**时是灰色空心圈，同区域蓝色像素为 0。
 *
 * 因此在选项所在行的左侧区域统计「蓝色像素数」即可稳定区分选中/未选中，
 * 且不依赖 OCR 文字、不依赖题库，是对「点击是否真正生效」的独立校验。
 */
object SelectionDetector {

    enum class State {
        /** 检测到蓝色实心圆点：已选中 */
        SELECTED,
        /** 未检测到蓝点：未选中 */
        UNSELECTED,
        /** 无法判断（无截屏 / 无坐标 / 读取异常）——调用方按「未确认」处理 */
        UNKNOWN
    }

    /**
     * 判定为已选中所需的最少蓝色像素数。
     * 实测选中约 1200、未选中为 0，取 250 兼顾低分辨率设备（720p 下约 540）。
     */
    const val MIN_BLUE_PIXELS = 250

    /**
     * 蓝色连续横向宽度上限（px）：超过即色块（导航按钮/彩条），不是勾选圆点。
     * 真机实测圆点直径 ≈50（小窗缩放后 ≈40），「上一题/下一题」按钮宽 ≥200——
     * 幻影选项坐标落在按钮上时，纯计数会误判 SELECTED（q90 误报暂停根因之二）。
     */
    const val DOT_MAX_RUN_PX = 120

    /**
     * 是否为控件的蓝色。
     * #0075FF → r=0,g=117,b=255：蓝通道高、且明显高于红/绿。
     * 页面蓝色按钮 (#2196F3 系) 也是蓝，因此扫描区域必须限制在选项行左侧。
     */
    fun isControlBlue(rgb: Int): Boolean {
        val r = (rgb shr 16) and 0xFF
        val g = (rgb shr 8) and 0xFF
        val b = rgb and 0xFF
        return b >= 150 && b - r >= 60 && b - g >= 20
    }

    /**
     * 在矩形区域 [x0,x1]×[y0,y1] 内统计蓝色像素。
     *
     * @param pixel 取像素函数（Android 侧传 Bitmap::getPixel）；为 null 表示无法取像素
     */
    fun detect(
        pixel: ((Int, Int) -> Int)?,
        x0: Int,
        x1: Int,
        y0: Int,
        y1: Int
    ): State {
        if (pixel == null) return State.UNKNOWN
        if (x1 <= x0 || y1 <= y0) return State.UNKNOWN
        var count = 0
        var maxRunPx = 0
        // 步长 2：既把取像素次数降到 1/4，又不影响判定（选中约 1200 像素）
        var y = y0
        while (y <= y1) {
            var run = 0
            var x = x0
            while (x <= x1) {
                if (isControlBlue(pixel(x, y))) {
                    count++
                    run++
                    if (run * 2 > maxRunPx) maxRunPx = run * 2
                } else run = 0
                x += 2
            }
            y += 2
        }
        // 宽幅蓝色横条 = 按钮/彩条，不是圆点（圆点直径 ≤50，横贯带宽的蓝必为色块）
        if (maxRunPx > DOT_MAX_RUN_PX) return State.UNSELECTED
        return if (count * 4 >= MIN_BLUE_PIXELS) State.SELECTED else State.UNSELECTED
    }

    /** 目标选项是否全部确认选中（空列表视为未确认） */
    fun allSelected(states: List<State>): Boolean =
        states.isNotEmpty() && states.all { it == State.SELECTED }

    /**
     * 选项行蓝点扫描带（自适应）。
     *
     * 单选圆圈总在选项文字的**左侧**，但它的绝对 x 取决于窗口模式——
     * 真机实测：全屏时圆心 x≈116，MIUI 小窗时整体右移到 x≈237，
     * 固定扫描带 [3%,20%] 在小窗下会漏检，造成「明明选中了却校验失败」。
     *
     * 因此从行首 (x=0) 扫到选项文字左侧 (centerX-12)：圆圈在文字左侧恒成立，
     * 蓝色判定 + 行带高度约束保证不会误计入其他蓝色 UI。
     */
    fun scanBand(centerX: Int): Pair<Int, Int> = 0 to (centerX - 12).coerceAtLeast(40)
}
