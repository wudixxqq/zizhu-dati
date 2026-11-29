package com.local.quizassist.engine

/**
 * 悬浮窗区域遮罩（纯 Kotlin，可 JVM 单测）。
 *
 * 根因（2026-11-27 真机定位）：悬浮窗会把**上一题的题干**作为状态信息显示出来，
 * OCR 会连同面板一起读出来；解析器选「最长的带题号行」当题干时，
 * 面板上的旧题干经常比新页面的题干更长 → 旧题干被当成当前题干
 * → 翻页判定「页面没变化」永远成立 → 每次翻页都超时暂停。
 *
 * 因此解析前必须把悬浮窗区域内的识别行整体剔除。
 * 面板边界由 FloatingPanel 在显示/拖动时上报（[activeBounds]）。
 */
object PanelMask {

    /** 屏幕上的矩形区域（像素），与 Android Rect 解耦以便 JVM 单测 */
    data class RectI(val left: Int, val top: Int, val right: Int, val bottom: Int)

    /** 当前悬浮窗边界；由 UI 层上报，隐藏时置 null（null = 无需过滤） */
    @Volatile
    var activeBounds: RectI? = null

    /** 坐标是否落在区域内（含 margin 容差，吸收 OCR 坐标误差） */
    fun isInside(x: Int, y: Int, r: RectI?, margin: Int = 12): Boolean {
        if (r == null) return false
        return x >= r.left - margin && x <= r.right + margin &&
            y >= r.top - margin && y <= r.bottom + margin
    }

    /**
     * 自家悬浮层/面板的文本特征——**与边界无关**：区域 LOCK 标签「区域识别中」
     * 画在区域框上沿外（真机 2026-11-29 13:57 q18：该标签叠在青色进度卡上被 OCR 读成
     * 「区域识别4」→ 幻影选项 idx=0，扫描带撞上青色卡像素 → 点前校验误判 SELECTED → 误停）。
     * 保守规则：题干/答案/统计行按前缀识别；其余只拦短行（≤14 字），
     * 避免误杀真实题目文本（如含「已暂停」字样的长题干）。
     */
    fun isOwnUiText(text: String): Boolean {
        val t = text.replace(" ", "")
        if (t.isEmpty()) return false
        if (listOf("题干：", "题干:", "答案：", "答案:", "总题", "✔").any { t.startsWith(it) }) {
            if (t.startsWith("总题")) return t.contains("匹配率")
            return true
        }
        if (t.length > 14) return false
        return listOf("区域识别", "拖拽", "确认（再点", "已暂停", "区域:", "区域：").any { t.contains(it) }
    }

    /** 剔除悬浮窗区域内 + 自家 UI 文本的识别行；bounds 为 null 时仍过滤文本黑名单 */
    fun filterOut(
        lines: List<OcrScreenParser.OcrLine>,
        bounds: RectI?
    ): List<OcrScreenParser.OcrLine> =
        lines.filterNot {
            isOwnUiText(it.text) || (bounds != null && isInside(it.center.x, it.center.y, bounds))
        }
}
