package com.local.quizassist.engine

/**
 * 窗口模式判定（纯逻辑，可 JVM 单测）。
 *
 * 真机实测（2026-11-27）：小程序处于 MIUI 小窗/自由窗口时，
 * 1) 截屏两侧出现桌面暗条；
 * 2) **注入的点击会错位**——点视觉上的 B 选项，实际选中的是 A（触摸坐标
 *    被小窗缩放映射，无法从应用侧换算）。
 * 结论：小窗模式下点击不可信，必须暂停并引导用户切全屏。
 */
object WindowMode {

    /** 采样列的平均亮度低于该值 → 判定为桌面暗条 */
    const val DARK_STRIP_LUM_THRESHOLD = 60.0

    /** 至少要采多少个样本才有判定意义 */
    const val MIN_SAMPLES = 8

    /**
     * @param luminances 屏幕左右边缘若干采样点的亮度 (0..255)
     */
    fun isDarkStrip(luminances: List<Int>): Boolean {
        if (luminances.size < MIN_SAMPLES) return false
        return luminances.average() < DARK_STRIP_LUM_THRESHOLD
    }

    /**
     * 小程序标题偏离屏幕中心 → 疑似小窗/分屏。
     * 真机实测：全屏时标题「在线练习」居中 (x≈w/2)，小窗时明显偏移 (x≈631, w=1080)。
     * 桌面壁纸是浅色时暗条启发式会失效，标题偏移是更可靠的信号。
     */
    fun isOffsetTitle(titleCenterX: Int, screenW: Int): Boolean {
        if (screenW <= 0) return false
        return kotlin.math.abs(titleCenterX - screenW / 2) > screenW * 0.06
    }
}
