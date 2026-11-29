package com.local.quizassist.ui

/**
 * 悬浮窗提示区文本格式化（纯 Kotlin，可 JVM 单测）。
 * 规范见 docs/ui-mockup-floating-panel.html：
 * 题干仅展示前 30 字，超出截断；多选答案「/」分隔，单条超 12 字截短。
 */
object AlertText {

    const val STEM_MAX = 50

    /** 题干：严格 ≤50 字——超出部分直接截断忽略（不加任何后缀，保证总长不超上限） */
    fun stem(s: String): String = s.take(STEM_MAX)

    /**
     * 答案：**完整展示所有正确选项，不得截断**（多选「/」分隔）+ 屏幕推断字母（如「（ACD）」）。
     * 无答案数据（未收录/题干歧义）返回 null → 提示区显示「未知（题库未收录）」由调用方兜底。
     */
    fun answers(list: List<String>, letters: String): String? {
        if (list.isEmpty()) return null
        val body = list.joinToString("/")
        return if (letters.isNotEmpty()) "$body（$letters）" else body
    }
}
