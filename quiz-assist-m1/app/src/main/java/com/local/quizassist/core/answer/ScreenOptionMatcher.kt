package com.local.quizassist.core.answer

import com.local.quizassist.core.Similarity
import com.local.quizassist.core.TextNormalizer
import com.local.quizassist.core.model.QuestionType

/**
 * 屏幕选项匹配：题库文字答案 ↔ 屏幕 OCR 选项文字。
 * 乱序兼容的最终一步——返回屏幕侧命中的选项下标（OCR 层负责带上点击坐标）。
 *
 * 注意：传入的 screenOptions 应为**已剥离 "A. " 字母前缀**的纯文字
 * （OCR 行解析属于 M3 交付，本类只做文字级匹配）。
 */
data class ScreenOptionMatch(
    val answerText: String,
    val optionIndex: Int,
    val score: Double
)

data class ScreenMatchResult(
    val matches: List<ScreenOptionMatch>,
    /** 没有在屏幕上找到对应选项的答案文字 */
    val unmatchedAnswers: List<String>,
    /** 多个答案文字命中了同一个屏幕选项（答案互相为子串等歧义） */
    val conflict: Boolean,
    /** conflict 经一对一贪心分配后消解为完整唯一分配（供上层日志区分路径） */
    val uniquelyAssigned: Boolean = false
) {
    val isComplete: Boolean get() = unmatchedAnswers.isEmpty() && !conflict
    val optionIndices: List<Int> get() = matches.map { it.optionIndex }.distinct().sorted()
}

object ScreenOptionMatcher {

    private const val EQUAL = 1.0
    private const val CONTAIN_BASE = 0.90

    /** 模糊兜底：最低对齐相似度（OCR 把选项字识错时用） */
    private const val FUZZY_MIN = 0.45
    /** 模糊兜底：最佳候选必须领先第二名这么多（避免「10秒」误配「10分钟」） */
    private const val FUZZY_MARGIN = 0.20
    /** 模糊兜底：答案文字太短（≤2 字）不参与，避免「对/错」类误配 */
    private const val FUZZY_MIN_ANSWER_LEN = 3
    /** 启用「长文本覆盖率」所需的最小长度（长短串都要达到） */
    private const val FUZZY_LONG_LEN = 12

    /** 优化项6：单字容错通道命中记分（低于主档，仅表示「已唯一确认」） */
    private const val EDIT_RESCUE_SCORE = 0.80
    /** 优化项6：单字容错所需最小长度与长度占比 */
    private const val EDIT_MIN_LEN = 4
    private const val EDIT_LEN_RATIO = 0.85

    private val yesAliases = listOf("对", "正确", "√", "是")
    private val noAliases = listOf("错", "错误", "×", "否")

    /**
     * @param threshold LCS 相似度阈值，包含关系不受此限制
     */
    fun match(
        type: QuestionType,
        answerTexts: List<String>,
        screenOptions: List<String>,
        threshold: Double = 0.80
    ): ScreenMatchResult {
        val normOptions = screenOptions.map { TextNormalizer.normalizeOption(it) }
        val matches = mutableListOf<ScreenOptionMatch>()
        val unmatched = mutableListOf<String>()

        for (ans in answerTexts) {
            val targets: List<String> =
                if (type == QuestionType.JUDGE) judgeAliases(ans) else listOf(ans)
            var bestIdx = -1
            var bestScore = 0.0
            for ((i, on) in normOptions.withIndex()) {
                if (on.isEmpty()) continue
                for (t in targets) {
                    val tn = TextNormalizer.normalizeOption(t)
                    if (tn.isEmpty()) continue
                    val score = scorePair(on, tn)
                    if (score > bestScore) {
                        bestScore = score
                        bestIdx = i
                    }
                }
            }
            if (bestIdx >= 0 && bestScore >= threshold) {
                matches += ScreenOptionMatch(ans, bestIdx, bestScore)
            } else {
                unmatched += ans
            }
        }

        // 模糊兜底：精确匹配失败的答案，若存在「唯一且明显领先」的候选则认它
        // （真机实测 OCR 会把「瞳孔散大」识成「瞳乳歆大」，LCS=0.5 低于阈值）
        val stillUnmatched = mutableListOf<String>()
        for (ans in unmatched) {
            val ansLen = TextNormalizer.normalizeOption(ans).length
            val candidates = normOptions.mapIndexedNotNull { i, on ->
                if (on.isEmpty()) return@mapIndexedNotNull null
                var best = 0.0
                for (t in if (type == QuestionType.JUDGE) judgeAliases(ans) else listOf(ans)) {
                    val tn = TextNormalizer.normalizeOption(t)
                    if (tn.isEmpty()) continue
                    // 模糊档用两种度量取大值：
                    // 1) 同位置字对齐率：OCR 错字多在词中间，首尾仍对齐
                    //    （瞳孔散大→瞳乳歆大 = 0.5；而 超过2秒→1-2秒 只有 0.25，不会误配）
                    // 2) 长文本覆盖率：屏幕把长选项截断/错字时，屏幕文字大部分都在答案里
                    //    （仅对长短串都 ≥12 字生效，避免「10秒」误配「10分钟」）
                    val s = if (on.contains(tn) || tn.contains(on)) CONTAIN_BASE else {
                        val aligned = alignedSimilarity(on, tn)
                        val minLen = minOf(on.length, tn.length)
                        val coverage =
                            if (minLen >= FUZZY_LONG_LEN) Similarity.lcsLength(on, tn).toDouble() / minLen else 0.0
                        maxOf(aligned, coverage)
                    }
                    if (s > best) best = s
                }
                if (best >= FUZZY_MIN) i to best else null
            }.sortedByDescending { it.second }

            val best = candidates.firstOrNull()
            val second = candidates.getOrNull(1)
            val uniqueEnough = best != null &&
                (second == null || best.second - second.second >= FUZZY_MARGIN)
            if (ansLen >= FUZZY_MIN_ANSWER_LEN && uniqueEnough) {
                matches += ScreenOptionMatch(ans, best!!.first, best.second)
            } else {
                stillUnmatched += ans
            }
        }

        // 优化项6（题干匹配 v3.0）：选项级**单字容错**通道。
        // 既有模糊档按同位置对齐率打分，两个形近候选分差 <0.20 时整条放弃（真机：
        // 答案「安全阀失效」屏幕 [安全阀失笑, 安全阀失效能]——后者对齐率更高却是 2 字差异）。
        // 本档用编辑距离做硬约束：距离 ≤1、双方长度 ≥4、长度占比 ≥0.85，
        // 且**全屏幕选项唯一命中**——同时命中两个即判歧义，宁可留给上层 Pause 绝不错点。
        val finalUnmatched = mutableListOf<String>()
        for (ans in stillUnmatched) {
            val targets = if (type == QuestionType.JUDGE) judgeAliases(ans) else listOf(ans)
            val hits = normOptions.mapIndexedNotNull { i, on ->
                if (on.isEmpty()) return@mapIndexedNotNull null
                val ok = targets.any { t ->
                    val tn = TextNormalizer.normalizeOption(t)
                    tn.isNotEmpty() && editClose(on, tn)
                }
                if (ok) i else null
            }
            if (hits.size == 1) {
                matches += ScreenOptionMatch(ans, hits.first(), EDIT_RESCUE_SCORE)
                com.local.quizassist.engine.DefenseCounters.optionEditRescue.incrementAndGet()
            } else {
                // 0 命中=真不在屏幕；≥2 命中=形近歧义——都保守交给上层（Pause/Skip）
                finalUnmatched += ans
            }
        }

        val conflict = matches.groupBy { it.optionIndex }.any { it.value.size > 1 }
        if (!conflict) return ScreenMatchResult(matches, finalUnmatched, false)
        // 唯一性校验（P1 纵深，docs/option-conflict-investigation.md）：
        // 上面主循环每个答案独立取 argmax，无一对一约束——答案文字含共同特征字段
        // （如两条答案都含「缺失或失效」）时，多条答案会同时抢占同一屏幕选项。
        // 贪心一对一重分配：答案×选项全矩阵按分数全局降序占位，每选项至多归一个答案；
        // 未卷入碰撞的答案保持原位（不惊扰已正确的匹配）。
        // 能完整分配 → 歧义消解（点击集合唯一确定）；
        // 不能（如题库重复数据、备选选项分数不足）→ 保持 conflict，PAUSE 保守原则不变。
        val resolved = uniqueAssign(type, answerTexts, normOptions, matches, threshold)
        return if (resolved != null) {
            ScreenMatchResult(resolved, emptyList(), conflict = false, uniquelyAssigned = true)
        } else {
            ScreenMatchResult(matches, stillUnmatched, conflict = true)
        }
    }

    /**
     * 主打分与「中文数字↔数字等价」取大（真机 q28：超短稀疏选项 rec 把「一、二」误读成
     * 「1」、「一」误读成「—」；rec 输入高度固定 48px，放大档救不回笔画分辨率，
     * 在匹配层消化这类形近混淆）。等价仅对纯数字表达式短串生效。
     */
    private fun scorePair(on: String, tn: String): Double {
        var score = pairScore(on, tn)
        val alt = digitForm(on) to digitForm(tn)
        if (alt.first != null || alt.second != null) {
            val s2 = pairScore(alt.first ?: on, alt.second ?: tn)
            // 等价通道胜出加微量优先权（封顶 0.999）——真机 q41 二次复现：
            // 选项 [二,一,1] 对答案「一、二」三路打平 0.95，argmax 先序落在错误行「二」；
            // 「1」是等价通道命中（原文 LCS=0），平分时必须优先于「原文包含」的错误行。
            if (s2 > score) score = minOf(s2 + 0.001, 0.999)
        }
        return score
    }

    /** 单对（归一化选项, 归一化答案）主打分：相等=1.0；包含=0.90+0.1×长度比；其余 LCS 比 */
    private fun pairScore(on: String, tn: String): Double = when {
        on == tn -> EQUAL
        on.contains(tn) || tn.contains(on) ->
            CONTAIN_BASE + 0.1 * minOf(on.length, tn.length) / maxOf(on.length, tn.length)
        else -> Similarity.lcsRatio(on, tn)
    }

    /**
     * 贪心一对一分配：把「多答案抢占同一选项」的碰撞消解为每答案一个唯一选项。
     *
     * 规则：
     * 1. 原匹配未落在碰撞选项上的答案**保持不动**（保留模糊兜底等既有结果）；
     * 2. 碰撞组答案与原本未匹配的答案一起释放，参与重分配；
     * 3. 重分配只用主打分档（≥threshold），模糊档分数过低不足以支撑占位——
     *    有未匹配答案时必然分配不完整 → 返回 null，行为与修复前一致（PAUSE）；
     * 4. 等分并列按答案序、选项序确定性排序；由于点击集合是 distinct 下标集，
     *    并列互换不改变最终点击结果。
     *
     * @return 完整分配后的全部匹配（每答案恰一个选项、每选项至多一答案）；无法完整分配返回 null
     */
    private fun uniqueAssign(
        type: QuestionType,
        answerTexts: List<String>,
        normOptions: List<String>,
        matches: List<ScreenOptionMatch>,
        threshold: Double
    ): List<ScreenOptionMatch>? {
        val collided = matches.groupBy { it.optionIndex }
            .filter { it.value.size > 1 }
            .keys
        val matchedByAnswer = matches.associateBy { it.answerText }
        val result = arrayOfNulls<ScreenOptionMatch>(answerTexts.size)
        val free = mutableListOf<Int>()
        for ((ai, ans) in answerTexts.withIndex()) {
            val m = matchedByAnswer[ans]
            if (m != null && m.optionIndex !in collided) result[ai] = m else free += ai
        }
        val used = result.mapNotNull { it?.optionIndex }.toHashSet()

        data class Edge(val ai: Int, val oi: Int, val score: Double)
        val edges = ArrayList<Edge>()
        for (ai in free) {
            val targets =
                if (type == QuestionType.JUDGE) judgeAliases(answerTexts[ai]) else listOf(answerTexts[ai])
            for ((oi, on) in normOptions.withIndex()) {
                if (oi in used || on.isEmpty()) continue
                var best = 0.0
                for (t in targets) {
                    val tn = TextNormalizer.normalizeOption(t)
                    if (tn.isEmpty()) continue
                    val s = scorePair(on, tn)
                    if (s > best) best = s
                }
                if (best >= threshold) edges += Edge(ai, oi, best)
            }
        }
        edges.sortWith(compareByDescending<Edge> { it.score }.thenBy { it.ai }.thenBy { it.oi })
        for (e in edges) {
            if (result[e.ai] != null || e.oi in used) continue
            result[e.ai] = ScreenOptionMatch(answerTexts[e.ai], e.oi, e.score)
            used += e.oi
        }
        return result.toList().takeIf { it.none { m -> m == null } }?.map { it!! }
    }

    /**
     * 中文数字 → 阿拉伯数字的等价形式。
     * 仅当短串（≤6 字符）完全由「数字/一~九/顿号逗号空格」构成时返回转换结果，
     * 否则返回 null（不参与等价打分）。「十」及以上不进表：题库选项未出现，避免组合歧义。
     */
    private val cnDigits = mapOf(
        '一' to '1', '二' to '2', '三' to '3', '四' to '4', '五' to '5',
        '六' to '6', '七' to '7', '八' to '8', '九' to '9'
    )
    private val numeralExpr = Regex("^[0-9一二三四五六七八九、，,\\s]+$")

    private fun digitForm(s: String): String? {
        if (s.isEmpty() || s.length > 6 || !numeralExpr.matches(s)) return null
        if (s.none { cnDigits.containsKey(it) }) return null
        val sb = StringBuilder(s.length)
        for (c in s) sb.append(cnDigits[c] ?: c)
        return sb.toString()
    }

    /** 判断题答案「对/错」扩展成屏幕可能显示的同义说法 */
    private fun judgeAliases(answerText: String): List<String> {
        val n = TextNormalizer.normalizeOption(answerText)
        return when {
            yesAliases.any { TextNormalizer.normalizeOption(it) == n } -> yesAliases
            noAliases.any { TextNormalizer.normalizeOption(it) == n } -> noAliases
            else -> listOf(answerText)
        }
    }

    /** 同位置字对齐率：位置相同的字符数 / 较长串长度 */
    private fun alignedSimilarity(a: String, b: String): Double {
        val maxLen = maxOf(a.length, b.length)
        if (maxLen == 0) return 0.0
        var same = 0
        val n = minOf(a.length, b.length)
        for (i in 0 until n) if (a[i] == b[i]) same++
        return same.toDouble() / maxLen
    }

    /** 优化项6：单字容错判定——长度 ≥4、长度占比 ≥0.85、编辑距离 ≤1 */
    private fun editClose(a: String, b: String): Boolean {
        if (a.length < EDIT_MIN_LEN || b.length < EDIT_MIN_LEN) return false
        if (minOf(a.length, b.length).toDouble() / maxOf(a.length, b.length) < EDIT_LEN_RATIO) return false
        return editDistanceAtMost1(a, b)
    }

    /** 有界编辑距离（≤1）：滚动数组 DP + 行最小值剪枝 */
    private fun editDistanceAtMost1(a: String, b: String): Boolean {
        if (kotlin.math.abs(a.length - b.length) > 1) return false
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = dp[0]
            dp[0] = i
            var rowMin = dp[0]
            for (j in 1..b.length) {
                val tmp = dp[j]
                dp[j] = minOf(
                    prev + if (a[i - 1] == b[j - 1]) 0 else 1,
                    dp[j] + 1,
                    dp[j - 1] + 1
                )
                prev = tmp
                if (dp[j] < rowMin) rowMin = dp[j]
            }
            if (rowMin > 1) return false
        }
        return dp[b.length] <= 1
    }
}
