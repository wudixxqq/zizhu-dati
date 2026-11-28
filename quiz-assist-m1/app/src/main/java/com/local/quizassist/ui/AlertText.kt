package com.local.quizassist.ui

/**
 * 悬浮窗提示区文本格式化（纯 Kotlin，可 JVM 单测）。
 * 规范见 docs/ui-mockup-floating-panel.html：
 * 题干仅展示前 30 字，超出截断；多选答案「/」分隔，单条超 12 字截短。
 */
object AlertText {

    const val STEM_MAX = 50
    const val ANSWER_ITEM_MAX = 12

    /** 题干：≤50 字原样；超长截断加省略号 */
    fun stem(s: String): String =
        if (s.length <= STEM_MAX) s else s.take(STEM_MAX) + "…"

    /**
     * 答案：题库文字答案（多选「/」分隔，单条 >12 字截短）+ 屏幕推断字母（如「（C）」）。
     * 无答案数据（未收录/题干歧义）返回 null → 提示区显示「未知（题库未收录）」由调用方兜底。
     */
    fun answers(list: List<String>, letters: String): String? {
        if (list.isEmpty()) return null
        val body = list.joinToString("/") {
            if (it.length <= ANSWER_ITEM_MAX) it else it.take(ANSWER_ITEM_MAX) + "…"
        }
        return if (letters.isNotEmpty()) "$body（$letters）" else body
    }
}
