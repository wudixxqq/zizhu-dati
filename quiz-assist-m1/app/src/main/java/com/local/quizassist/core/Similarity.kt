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
}
