package com.local.quizassist.core

/**
 * 文本归一化：题库题干 / OCR 题干 / 选项文字统一走同一入口，
 * 保证两边比较时口径一致。
 *
 * 规则：
 * 1. 去掉题号前缀（"1." "12、" 等）
 * 2. 全角字符转半角（含全角数字、字母、空格）
 * 3. **繁体转简体**（OCR 偶发繁简混排，实测出现过「特种设設备」「主要负責人」）
 * 4. 只保留字母/数字（中文属 letter），去掉全部标点与空白
 *    —— "[ ]" "( )" 占位符、"。"、"（）"、"—" 等全部消失，
 *    因此 "1-2秒" 与 "1—2秒"、"80-100次/分" 的连字符差异自动抹平
 * 5. 统一小写
 */
object TextNormalizer {

    private val leadingNumber = Regex("^\\s*\\d+\\s*[.、．,，:：)）]\\s*")

    /**
     * 优化项2（题干匹配 v3.0）：高频 UI 题型标签前缀剥离（两侧同口径——
     * 题库题干与 OCR 题干走同一入口，无需 DB 迁移；normalizedStem 列仅导入去重使用）。
     *
     * 真机 L4 根因：屏幕题型标签被 OCR 并进题干行首（如「★[单选] 12. …」），
     * 归一化剥符号后「单选」二字与题号数字残留 6+ 个无关字符，锚定通道被击穿。
     *
     * 保守边界（防误伤真实题干）：
     * - 括号形态必须成对：`[单选题]` `（多选）` `【判断】`（前导 ★ 等非字母数字符号一并吃掉）；
     * - 裸形态必须后跟分隔符：「单选题：」「必答题、」剥，「判断题的答题时限」「判断火场方向」
     *   这类以「判断」开头的正常题干**不剥**（后跟汉字即不命中）。
     */
    private val leadingTypeLabel = Regex(
        "^[^\\p{L}\\p{Nd}]*[【\\[（(]\\s*(?:单选|多选|判断|必答)(?:题)?\\s*[】\\])）][\\s:：、.。]*" +
            "|^(?:单选|多选|判断|必答)题?[\\s:：、.。]+"
    )

    fun normalize(raw: String): String {
        var s = raw.trim()
        // 去题号**前**剥一次：「[单选题] 12.题干」
        s = s.replace(leadingTypeLabel, "")
        s = s.replace(leadingNumber, "")
        // 去题号**后**再剥一次：「12.单选题：题干」
        s = s.replace(leadingTypeLabel, "")
        return normalizeBody(s)
    }

    /**
     * 选项/答案文字的归一化：**不去题号前缀**，只做繁简、全角半角、去标点、小写。
     *
     * 为什么要单独一套：题干去题号是合理的（"1.题干"），
     * 但选项文字不能去——「30：2」「15:2」「5:1」这类选项本身就是「数字+冒号」，
     * 用题干规则会被剥成 "2"/"1"/""，导致答案文字永远匹配不上
     * （真机实测「屏幕未找到答案文字：30：2」，屏幕选项为「30:」）。
     *
     * 标点一律不参与比较（用户要求）：比较口径 = 汉字 + 字母 + 数字。
     */
    fun normalizeOption(raw: String): String = normalizeBody(raw.trim())

    /** 公共部分：繁简 → 全角半角 → 只保留字母数字 → 小写 */
    private fun normalizeBody(raw: String): String {
        // 繁简归一（必须在标点剥离前做，避免漏掉偏旁替换）
        val s = TraditionalSimplified.convert(raw)
        val sb = StringBuilder(s.length)
        for (ch in s) {
            when {
                ch == '\u3000' -> sb.append(' ')                       // 全角空格
                ch in '\uFF01'..'\uFF5E' -> sb.append(ch - 0xFEE0)     // 全角→半角
                else -> sb.append(ch)
            }
        }
        return sb.toString().filter { it.isLetterOrDigit() }.lowercase()
    }
}
