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
     * 优化项2（题干匹配 v3.0）：锚定通道允许跳过的 OCR 首部噪声字符数。
     * 4→6：真机 L4 头部击穿——标签/图标残留清洗后仍可能剩 5~6 个无关字符；
     * 配合 TextNormalizer 的 UI 标签剥离，6 已覆盖实测形态，再宽会放大误锚定风险。
     */
    private val anchorWindow: Int = 6,
    /**
     * 参与「截断容错」匹配的最短题干长度（归一化后，取两者的较短者）。
     * 真机实测 OCR 会把尾部噪声一起读进来（如「…指标[1。(VPN」），
     * 导致 OCR 题干比题库题干**更长**——所以这里必须双向可比，不能要求题库更长。
     */
    private val minTruncatedLength: Int = 6
) {
    private class Candidate(val question: Question, val score: Double, val norm: String)

    private data class Scores(
        val full: List<Candidate>,          // 完整相似度（降序）
        val containing: List<Candidate>,     // 宽松包含：公共部分可出现在任意位置（降序）
        val anchored: List<Candidate>       // 锚定包含：公共部分必须在 OCR 题干开头（降序）
    )

    private val indexed: List<Pair<String, Question>> =
        questions.map { TextNormalizer.normalize(it.stem) to it }
            .filter { it.first.isNotEmpty() }

    /**
     * 优化项4（docs 题干匹配 v3.0）：同形多题列表而非单值覆盖。
     * 归一化剥离全部标点后，仅靠标点区分的题目会得到相同 key——旧实现 `toMap()`
     * 让后者静默覆盖前者，屏幕上出现的恰是被覆盖那道时必然卡 Pause。
     * 现在 size>1 时走 ambiguous → 交 MatchDecider 消歧三通道，由屏幕选项选出唯一解。
     */
    private val exactIndex: Map<String, List<Question>> =
        indexed.groupBy(keySelector = { it.first }, valueTransform = { it.second })

    /** 全库题目（优化项3：零命中时的选项反查救援需要遍历全库，不受候选打分门槛限制） */
    val allQuestions: List<Question> = indexed.map { it.second }

    /** 对给定题干打分，返回三个通道的候选（均按分数降序） */
    private fun score(normalized: String, pool: List<Pair<String, Question>> = indexed): Scores {
        val containing = mutableListOf<Candidate>()
        val anchored = mutableListOf<Candidate>()
        val fullList = pool.map { (s, q) ->
            val lcs = Similarity.lcsLength(normalized, s)
            val full = lcs.toDouble() / maxOf(normalized.length, s.length)
            // 双向覆盖率：OCR 题干可能只截到首行（比题库短），
            // 也可能多读了尾部噪声（比题库长）——两种情况都要能命中。
            val shorter = minOf(normalized.length, s.length)
            if (shorter >= minTruncatedLength) {
                val coverage = lcs.toDouble() / shorter
                if (coverage >= truncatedCoverage) containing += Candidate(q, coverage, s)

                // 锚定覆盖率：公共部分必须落在 OCR 题干的**开头**（容忍前几个字符的 OCR 噪声）。
                // 真机 q19 根因（2026-11-29）：宽松 LCS 允许公共部分出现在任意位置，
                // 当 OCR 题干比候选题**长**时，「候选内容被套在题干中间」也会算出高覆盖率
                // → 误命中共享法规长名的另一道题（id=108 答案「2026.9.30」）。
                val anchoredLcs = Similarity.anchoredLcsLength(normalized, s, anchorWindow)
                val anchoredCoverage = anchoredLcs.toDouble() / shorter
                if (anchoredCoverage >= truncatedCoverage) anchored += Candidate(q, anchoredCoverage, s)
            }
            Candidate(q, full, s)
        }.sortedByDescending { it.score }

        return Scores(
            full = fullList,
            containing = containing.sortedByDescending { it.score },
            anchored = anchored.sortedByDescending { it.score }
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
        exactIndex[n]?.let { sameShape ->
            // 同形多题：不猜——标记 ambiguous 交给消歧三通道（屏幕选项是强过滤条件）
            if (sameShape.size > 1) {
                return MatchResult(sameShape.first(), 1.0, byExact = true, ambiguous = true)
            }
            return MatchResult(sameShape.first(), 1.0, byExact = true)
        }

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
        // 多道题都锚定包含 OCR 题干 → 仅凭这段文字无法区分，必须判歧义
        val multiContaining = scores.anchored.size >= 2

        // 二级：完整相似度
        scores.full.firstOrNull()?.let { top ->
            if (top.score >= threshold) {
                val second = scores.full.getOrNull(1)
                val secondScore = second?.score ?: -1.0
                var closeRace = secondScore >= threshold && (top.score - secondScore) < ambiguityMargin
                var ambiguous = closeRace || multiContaining
                // 优化项5（题干匹配 v3.0）：closeRace/同包含僵局时用「数字串+否定词」关键信号裁决。
                // 只在**完整相似度通道**生效——能进本通道说明屏幕题干基本完整（截断帧的完整
                // 相似度到不了 0.85），屏幕上的数字/否定词即全集信号，判等可靠；
                // 截断通道屏幕可能缺尾部数字，信号不可比，维持保守判定。
                if (ambiguous && keySignalUniqueAgrees(n, top, scores.full.filter { it.score >= threshold })) {
                    com.local.quizassist.engine.RunLog.i(
                        "关键信号消歧：正题数字/否定词与屏幕唯一一致（次优冲突），判非歧义按它作答"
                    )
                    com.local.quizassist.engine.DefenseCounters.disambigKeySignal.incrementAndGet()
                    ambiguous = false
                }
                return MatchResult(top.question, top.score, byExact = false, ambiguous = ambiguous)
            }
        }

        // 三级：截断容错（**锚定**覆盖率）
        // 只认「公共部分出现在 OCR 题干开头」的候选——真机 q19 根因：
        // 宽松覆盖率会把「被套在题干中间的共享法规长名」误判成截断容错，答出别的题。
        if (scores.anchored.isNotEmpty()) {
            val top = scores.anchored[0]
            val secondScore = scores.anchored.getOrNull(1)?.score ?: -1.0
            val closeRace = (top.score - secondScore) < ambiguityMargin
            return MatchResult(
                top.question, top.score, byExact = false,
                ambiguous = closeRace || multiContaining, truncated = true
            )
        }
        return null
    }

    /**
     * 优化项5：题干关键信号 = 数字串序列 + 否定词计数（不/未/无/非/禁）。
     * 「10-12次 vs 10-13次」「应当 vs 不得」这类题全句 LCS 都 ≥0.85 且分差 <0.05，
     * 但数字与否定词是**离散可判等**的硬特征，足以区分。
     */
    private fun keySignals(s: String): Pair<List<String>, Int> {
        val digits = Regex("\\d+").findAll(s).map { it.value }.toList()
        var neg = 0
        for (ch in s) if (ch in "不未无非禁") neg++
        return digits to neg
    }

    /**
     * 仅当达标候选中**有且仅有一题**的关键信号与屏幕完全一致、且该题正是第一名才裁决；
     * 都一致、都不一致、或一致者不是第一名 → 不干预（保守交消歧三通道/Pause，绝不倒向次优）。
     */
    private fun keySignalUniqueAgrees(screenNorm: String, top: Candidate, pool: List<Candidate>): Boolean {
        if (pool.size < 2) return false
        val s = keySignals(screenNorm)
        val agreed = pool.filter { keySignals(it.norm) == s }
        return agreed.size == 1 && agreed.first() === top
    }

    /** 返回最相近的候选题目（用于歧义时把相似题干展示给用户判断）。 */
    fun matchCandidates(
        ocrStem: String, limit: Int = 3,
        preferType: com.local.quizassist.core.model.QuestionType? = null
    ): List<MatchResult> {
        val n = TextNormalizer.normalize(ocrStem)
        if (n.isEmpty()) return emptyList()
        // 同形多题全部进候选池（优化项4）：消歧三通道靠屏幕选项区分它们
        exactIndex[n]?.let { list -> return list.map { MatchResult(it, 1.0, byExact = true) } }

        val pool = if (preferType != null) {
            indexed.filter { it.second.type == preferType }.ifEmpty { indexed }
        } else indexed
        val scores = score(n, pool)
        // 候选列表用**宽松**覆盖率：歧义消歧需要看到「差一点」的候选（题库真题可能只差一个字），
        // 展示给用户的候选越全越好；真正的作答决策走 matchOn 的锚定通道。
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
