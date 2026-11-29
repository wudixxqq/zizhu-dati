package com.local.quizassist.core

/**
 * 相似度计算：LCS（最长公共子序列）比率。
 * 对 OCR 的漏字/错字/乱序标点比编辑距离更稳，中文短文本足够用。
 */
object Similarity {

    fun lcsLength(a: String, b: String): Int {
        if (a.isEmpty() || b.isEmpty()) return 0
        val shorter = if (a.length <= b.length) a else b
        val longer = if (shorter === a) b else a
        val dp = IntArray(shorter.length + 1)
        for (i in longer.indices) {
            var prev = 0
            for (j in shorter.indices) {
                val tmp = dp[j + 1]
                dp[j + 1] = if (longer[i] == shorter[j]) prev + 1 else maxOf(dp[j + 1], dp[j])
                prev = tmp
            }
        }
        return dp[shorter.length]
    }

    /** lcs / max(两串归一化后长度)，范围 [0, 1] */
    fun lcsRatio(a: String, b: String): Double {
        if (a.isEmpty() && b.isEmpty()) return 1.0
        if (a.isEmpty() || b.isEmpty()) return 0.0
        return lcsLength(a, b).toDouble() / maxOf(a.length, b.length)
    }

    /**
     * **锚定** LCS：公共部分必须出现在 [a] 的开头（最多允许前 [anchorWindow] 个字符作为噪声跳过）。
     *
     * 背景（2026-11-29 真机 q19「屏幕未找到答案文字：2026.9.30」根因）：
     * 普通 LCS 允许公共部分出现在**任意位置**。当 OCR 题干比候选题**长**时，
     * 「候选内容被 OCR 题干包含在中间」也会算出很高的覆盖率 →
     * 误命中**共享法规长名**的另一道题（id=108「…隐患判定准则》自（ ）实施」
     * 被 q19 题干里的「…隐患判定标准」套住，覆盖率 0.871）。
     *
     * 真正的「屏幕截断容错」一定是：公共部分出现在题干**开头**
     * （屏幕只显示题干首行，题库题干更长；或 OCR 多读了尾部噪声，候选是 OCR 的前缀）。
     * 锚定后，上述误命中的锚点字符不在候选里 → 直接排除。
     *
     * @param anchorWindow OCR 题干开头允许跳过的字符数（容忍 OCR 首部噪声）
     */
    fun anchoredLcsLength(a: String, b: String, anchorWindow: Int = 4): Int {
        if (a.isEmpty() || b.isEmpty()) return 0
        var best = 0
        val limit = minOf(anchorWindow, a.length)
        for (skip in 0 until limit) {
            val anchor = a[skip]
            var j = b.indexOf(anchor)
            while (j >= 0) {
                val matched = 1 + lcsLength(a.substring(skip + 1), b.substring(j + 1))
                if (matched > best) best = matched
                j = b.indexOf(anchor, j + 1)
            }
            if (best >= a.length) return best   // 已完全覆盖 OCR 题干，无需再找
        }
        return best
    }
}
