package com.local.quizassist.core.matcher

import com.local.quizassist.core.Similarity
import com.local.quizassist.core.TextNormalizer
import com.local.quizassist.core.model.MatchResult
import com.local.quizassist.core.model.Question

/**
 * 题干匹配引擎。
 *
 * 三级匹配：
 * 1. 归一化后精确命中（Map 索引，O(1)）——绝大多数场景走这条
 * 2. 完整相似度（LCS / 较长串长度，阈值默认 0.85），吸收 OCR 错字/漏字
 * 3. **截断容错**（真机实测必需）：屏幕题干折成两行时，快照只拿到首行，
 *    完整相似度必然低于阈值（约 0.5~0.7）。此时改用「覆盖率」= LCS / OCR 题干长度，
 *    仅当题库题干比 OCR 题干长（即 OCR 是被截断的一方）时成立。
 *
 * 安全约束：前两名分数差距过小 → ambiguous=true，由上层暂停，**绝不猜测**。
 */
class QuestionMatcher(
    questions: List<Question>,
    private val threshold: Double = 0.85,
    /** 截断容错：OCR 题干被题库题干覆盖的最低比例 */
    private val truncatedCoverage: Double = 0.85,
    /** 前两名分差小于该值 → 判歧义 */
    private val ambiguityMargin: Double = 0.05,
    /**
     * 参与「截断容错」匹配的最短题干长度（归一化后，取两者的较短者）。
     * 真机实测 OCR 会把尾部噪声一起读进来（如「…指标[1。(VPN」），
     * 导致 OCR 题干比题库题干**更长**——所以这里必须双向可比，不能要求题库更长。
     */
    private val minTruncatedLength: Int = 6
) {
    private class Candidate(val question: Question, val score: Double)

    private data class Scores(
        val full: List<Candidate>,        // 完整相似度（降序）
        val containing: List<Candidate>   // 完整包含 OCR 题干（覆盖率，降序）
    )

    private val indexed: List<Pair<String, Question>> =
        questions.map { TextNormalizer.normalize(it.stem) to it }
            .filter { it.first.isNotEmpty() }

    private val exactIndex: Map<String, Question> = indexed.toMap()

    /** 对给定题干打分，返回两个通道的候选（均按分数降序） */
    private fun score(normalized: String, pool: List<Pair<String, Question>> = indexed): Scores {
        val containing = mutableListOf<Candidate>()
        val fullList = pool.map { (s, q) ->
            val lcs = Similarity.lcsLength(normalized, s)
            val full = lcs.toDouble() / maxOf(normalized.length, s.length)
            // 双向覆盖率：OCR 题干可能只截到首行（比题库短），
            // 也可能多读了尾部噪声（比题库长）——两种情况都要能命中。
            val shorter = minOf(normalized.length, s.length)
            if (shorter >= minTruncatedLength) {
                val coverage = lcs.toDouble() / shorter
                if (coverage >= truncatedCoverage) containing += Candidate(q, coverage)
            }
            Candidate(q, full)
        }.sortedByDescending { it.score }

        return Scores(
            full = fullList,
            containing = containing.sortedByDescending { it.score }
        )
    }

    /**
     * @param preferType P2（docs/judge-ambiguity-investigation.md 修复3）：优先只在同题型内匹配
     * （判断题屏幕不再命中共享法规长名称的单选题）。**安全回退**：同题型内无匹配
     * 时仍回到全量匹配——题型推断错误绝不导致漏题。
     */
    fun match(ocrStem: String, preferType: com.local.quizassist.core.model.QuestionType? = null): MatchResult? {
        val n = TextNormalizer.normalize(ocrStem)
        if (n.isEmpty()) return null
        exactIndex[n]?.let { return MatchResult(it, 1.0, byExact = true) }

        if (preferType != null) {
            val sameType = indexed.filter { it.second.type == preferType }
            if (sameType.isNotEmpty()) {
                matchOn(n, sameType)?.let { return it }
                // 同题型无果 → 回退全量（题型误判不漏题）
            }
        }
        return matchOn(n, indexed)
    }

    private fun matchOn(n: String, pool: List<Pair<String, Question>>): MatchResult? {
        val scores = score(n, pool)
        // 多道题都完整包含 OCR 题干 → 仅凭这段文字无法区分，任何通道都必须判歧义
        val multiContaining = scores.containing.size >= 2

        // 二级：完整相似度
        scores.full.firstOrNull()?.let { top ->
            if (top.score >= threshold) {
                val second = scores.full.getOrNull(1)?.score ?: -1.0
                val closeRace = second >= threshold && (top.score - second) < ambiguityMargin
                return MatchResult(top.question, top.score, byExact = false, ambiguous = closeRace || multiContaining)
            }
        }

        // 三级：截断容错
        if (scores.containing.isNotEmpty()) {
            val top = scores.containing[0]
            val second = scores.containing.getOrNull(1)?.score ?: -1.0
            val closeRace = (top.score - second) < ambiguityMargin
            return MatchResult(
                top.question, top.score, byExact = false,
                ambiguous = closeRace || multiContaining, truncated = true
            )
        }
        return null
    }

    /** 返回最相近的候选题目（用于歧义时把相似题干展示给用户判断）。 */
    fun matchCandidates(
        ocrStem: String, limit: Int = 3,
        preferType: com.local.quizassist.core.model.QuestionType? = null
    ): List<MatchResult> {
        val n = TextNormalizer.normalize(ocrStem)
        if (n.isEmpty()) return emptyList()
        exactIndex[n]?.let { return listOf(MatchResult(it, 1.0, byExact = true)) }

        val pool = if (preferType != null) {
            indexed.filter { it.second.type == preferType }.ifEmpty { indexed }
        } else indexed
        val scores = score(n, pool)
        val picked = if (scores.containing.size >= 2) {
            scores.containing
        } else {
            scores.full.filter { it.score >= threshold * 0.85 }
        }
        val containingSet = scores.containing.toSet()
        return picked.take(if (limit <= 0) picked.size else limit).map {
            MatchResult(
                it.question, it.score, byExact = false,
                ambiguous = false, truncated = containingSet.contains(it)
            )
        }
    }

    /** 返回按分数降序的候选列表，用于匹配歧义时的人工展示 */
    fun matchAll(ocrStem: String, limit: Int = 3): List<MatchResult> {
        val n = TextNormalizer.normalize(ocrStem)
        if (n.isEmpty()) return emptyList()
        return indexed
            .map { (s, q) ->
                if (s == n) MatchResult(q, 1.0, byExact = true)
                else MatchResult(q, Similarity.lcsRatio(n, s), byExact = false)
            }
            .filter { it.score >= threshold }
            .sortedByDescending { it.score }
            .take(limit)
    }
}
