package com.local.quizassist.engine

import com.local.quizassist.core.TextNormalizer
import com.local.quizassist.core.answer.ScreenOptionMatch
import com.local.quizassist.core.answer.ScreenOptionMatcher
import com.local.quizassist.core.answer.ScreenMatchResult
import com.local.quizassist.core.matcher.QuestionMatcher
import com.local.quizassist.core.model.Question
import com.local.quizassist.engine.model.FlowDecision
import com.local.quizassist.engine.model.ScreenSnapshot

/**
 * 匹配决策器（纯 Kotlin，可 JVM 单测）：串联 M1 的两级匹配引擎，产出点击决策。
 *
 * 链路（乱序兼容）：
 *   快照题干 → QuestionMatcher → 题库 Question.answerTexts（文字答案）
 *            → ScreenOptionMatcher(type, answerTexts, 屏幕纯文字) → 屏幕选项下标
 *
 * 保守策略：未收录 → Skip；歧义/缺失 → Pause；提交页 → StopAtSubmit，绝不为任一答案点击提交。
 */
class MatchDecider(private val matcher: QuestionMatcher) {

    fun decide(snapshot: ScreenSnapshot): FlowDecision {
        if (snapshot.isSubmitScreen) return FlowDecision.StopAtSubmit
        if (snapshot.stem.isBlank() || snapshot.options.isEmpty()) return FlowDecision.NoQuestion

        // P2：按屏幕题型优先过滤候选（判断题屏不再命中共享法规名称的单选题），带安全回退
        var match = matcher.match(snapshot.stem, snapshot.type)
        if (match == null) {
            // 优化项3（题干匹配 v3.0）：零命中选项反查救援——题干三通道全灭（严重错字/
            // 首部噪声击穿锚定窗口）时，屏幕选项仍可能唯一反查出题目。
            // 高门槛：全库有且仅有一道题的答案文字完整无歧义命中屏幕选项，
            // 且题干与屏幕有基础字符交集（≥0.45，排除纯巧合）；否则维持 Skip。
            val rescued = rescueByFullBankOptions(snapshot) ?: return FlowDecision.Skip
            match = com.local.quizassist.core.model.MatchResult(rescued.question, rescued.sim, byExact = false)
        }

        // 命中多道难以区分的题目
        var question = if (match.ambiguous) {
            if (match.byExact) {
                RunLog.i("同形题消歧：精确通道命中 ${match.question.stem.take(20)} 的同形多题，按屏幕选项消歧")
                DefenseCounters.exactSameShape.incrementAndGet()
            }
            // 消歧时取**全量**候选（首行相同的一批题覆盖率都是 1.00，正题可能排在很后面，
            // 真机实测同首行可达数十道）；屏幕选项是强过滤条件，全量过滤不会误判。
            // 展示给用户时仍只列前 3 条。
            val candidates = matcher.matchCandidates(snapshot.stem, limit = Int.MAX_VALUE, preferType = snapshot.type)

            // 安全消歧（方案A + P0 修复，docs/judge-ambiguity-investigation.md）：
            // 命中数**复用主路径 ScreenOptionMatcher 语义**——判断题同义词（对→正确/√/是）、
            // 模糊兜底、乱序兼容全部一致。旧实现用「简单包含」比对，判断题答案「对」
            // 永远无法包含于屏幕「正确」→ 候选命中恒 0 → 消歧必然失败（真机 q87/q69 根因）。
            val matchResults = candidates.map { c ->
                ScreenOptionMatcher.match(
                    type = c.question.type,
                    answerTexts = c.question.answerTexts,
                    screenOptions = snapshot.optionTexts
                )
            }
            val hits = matchResults.map { it.matches.size }
            val maxHit = hits.maxOrNull() ?: 0
            val winners = hits.indices.filter { hits[it] == maxHit }
            // P1 答案共识（真机 q69：3 道同前缀判断题答案全部「对」）：
            // 候选无法唯一确定，但**每道候选的答案都能完整匹配且点击目标完全相同**——
            // 无论正题是哪一道，点击结果一致，歧义不影响作答，直接按共识点击（日志如实注明）。
            val consensus = matchResults.map { it.optionIndices }.distinct()
            if (candidates.isNotEmpty() && matchResults.all { it.isComplete } &&
                consensus.size == 1 && consensus.first().isNotEmpty()
            ) {
                val chosen = candidates[winners.first().coerceAtLeast(0)]
                RunLog.i(
                    "答案共识消歧：${candidates.size} 道候选点击目标完全一致 " +
                        "(${consensus.first()})，无需确定具体题目，直接作答"
                )
                DefenseCounters.disambigConsensus.incrementAndGet()
                chosen.question
            } else if (maxHit >= 1 && winners.size == 1) {
                val chosen = candidates[winners.first()]
                RunLog.i(
                    "歧义消解：候选「${chosen.question.stem.take(24)}」答案命中 " +
                        "${maxHit}/${chosen.question.answerTexts.size}（其余候选命中更少），按它作答"
                )
                DefenseCounters.disambigHits.incrementAndGet()
                chosen.question
            } else if (winners.size > 1 && maxHit >= 1 && run {
                    // 命中数并列 → **题干得分维度**消歧（真机 q7 数字题 2026-11-29 10:41）：
                    // 脏帧题干同时套住两道候选（1.00 精确 + 0.89 误命中），答案命中数又打平
                    // （其中一道还是「53 ⊃ 5」包含假命中）——旧逻辑直接 PAUSE。
                    // 得分差 ≥0.05 即认为正题可辨；包含打分本身不能收紧（数字等价修复依赖它），故在消歧层解。
                    val ranked = winners.sortedByDescending { candidates[it].score }
                    ranked.size >= 2 &&
                        candidates[ranked.first()].score - candidates[ranked[1]].score >= FlowPolicy.STEM_SCORE_MARGIN
                }
            ) {
                val best = candidates[winners.sortedByDescending { candidates[it].score }.first()]
                val secondScore = candidates[winners.sortedByDescending { candidates[it].score }[1]].score
                RunLog.i(
                    "得分消歧：候选「${best.question.stem.take(20)}」题干得分 " +
                        "${String.format(java.util.Locale.US, "%.2f", best.score)} 显著高于次高 " +
                        "${String.format(java.util.Locale.US, "%.2f", secondScore)}（命中数并列），按它作答"
                )
                DefenseCounters.disambigScore.incrementAndGet()
                best.question
            } else {
                // 无法唯一确定：把候选题干展示出来（附命中数便于排查），请用户对照屏幕判断
                val detail = candidates.take(3).mapIndexed { i, c ->
                    "候选${i + 1}[${String.format(java.util.Locale.US, "%.2f", c.score)},命中${hits[i]}]：${c.question.stem.take(26)}" +
                        " 答案=${c.question.answerTexts.joinToString("/")}"
                }
                return FlowDecision.Pause(
                    "题干命中 ${candidates.size} 道相似题目，无法唯一确定（请对照屏幕判断后手动作答）",
                    detail, stem = snapshot.stem
                )
            }
        } else {
            match.question
        }

        var screenMatch = ScreenOptionMatcher.match(
            type = question.type,
            answerTexts = question.answerTexts,
            screenOptions = snapshot.optionTexts
        )
        if (screenMatch.uniquelyAssigned) {
            RunLog.i("唯一性分配：多答案争用同一选项已按全局分数消解，点击目标=${screenMatch.optionIndices}")
        }

        // 集合补全推断：屏幕某个选项的**正文整段没被 OCR 读出来**（只剩字母，如「B.技术」只识别出「B.」），
        // 此时文字匹配必然缺一项。若答案数与屏幕选项数一致、且只有一条答案没匹配上、
        // 也只有一个选项正文为空 → 剩余答案只能落在该选项上（数学上唯一，不是猜测）。
        if (!screenMatch.isComplete && !screenMatch.conflict) {
            val blankIdx = snapshot.options.indices.filter { snapshot.options[it].text.isBlank() }
            if (screenMatch.unmatchedAnswers.size == 1 && blankIdx.size == 1 &&
                snapshot.options.size == question.answerTexts.size
            ) {
                val missing = screenMatch.unmatchedAnswers.first()
                RunLog.i("集合补全：「$missing」推断落在正文未识别的选项 idx=${blankIdx.first()}")
                screenMatch = screenMatch.copy(
                    matches = screenMatch.matches +
                        ScreenOptionMatch(missing, blankIdx.first(), 0.75),
                    unmatchedAnswers = emptyList()
                )
            }
        }

        if (!screenMatch.isComplete) {
            // 兜底救援：当前题目的答案文字在屏幕上找不到时，很可能是**匹配到了错的题**
            // （真机 q19 根因：共享法规长名的两道题，匹配器选中了另一道）。
            // 屏幕选项是强过滤条件 → 用**全量候选**再找一遍「答案文字确实都在屏幕上」的题。
            // 只有唯一解才采用；找不到或多个解 → 保持 PAUSE（保守，绝不乱点）。
            val rescued = rescueByScreenOptions(snapshot, question)
            if (rescued != null) {
                RunLog.i(
                    "候选救援：原命中题答案未出现在屏幕上，改用全量候选中" +
                        "答案完全匹配的「${rescued.question.stem.take(20)}」"
                )
                question = rescued.question
                screenMatch = rescued.match
            }
        }

        if (!screenMatch.isComplete) {
            if (screenMatch.conflict) DefenseCounters.conflictPause.incrementAndGet()
            val reason = when {
                screenMatch.conflict -> "答案文字命中多个屏幕选项（歧义）"
                screenMatch.unmatchedAnswers.isNotEmpty() -> "屏幕未找到答案文字：${screenMatch.unmatchedAnswers.joinToString("、")}"
                else -> "答案匹配不完整"
            }
            val detail = screenMatch.unmatchedAnswers + screenMatch.matches.map { "idx=${it.optionIndex} ${it.answerText}" }
            // 提示区数据：题干 + 题库答案（字母推断不出来就不给，避免误导）
            return FlowDecision.Pause(
                reason, detail,
                stem = snapshot.stem, answerTexts = question.answerTexts
            )
        }

        // 并框防御（真机 q41 12:39：OCR 把 B「二」/C「一、二」两行并成一个检测框「二一、二」，
        // 答案「一、二」经包含通道命中并框 → 点击落在并框中心，实际命中了 B 行）。
        // 规则：非精确得分命中的选项文字里，若**完整包含题库其他选项的文字** → 判为并框歧义，
        // 保守暂停并给出正确答案（绝不点并框）。精确命中（1.00）不受影响。
        if (question.type != com.local.quizassist.core.model.QuestionType.JUDGE) {
            val merged = screenMatch.matches.firstOrNull { m ->
                if (m.score >= 0.999) return@firstOrNull false
                val on = TextNormalizer.normalizeOption(
                    snapshot.optionTexts.getOrElse(m.optionIndex) { "" }
                )
                val ansNorm = TextNormalizer.normalizeOption(m.answerText)
                if (on.isEmpty() || ansNorm.isEmpty()) return@firstOrNull false
                val at = on.indexOf(ansNorm)
                if (at < 0) return@firstOrNull false
                // 关键：剔除答案文字后的**残余**里仍完整含其他题库选项才算并框——
                // 直接看 on 会误伤题库语义包含（「甲类物品混放」本就含「物品混放」）。
                val residual = on.substring(0, at) + on.substring(at + ansNorm.length)
                question.options.any { bo ->
                    val bn = TextNormalizer.normalizeOption(bo.text)
                    bn.isNotEmpty() && bn != ansNorm && residual.contains(bn)
                }
            }
            if (merged != null) {
                val onText = snapshot.optionTexts.getOrElse(merged.optionIndex) { "" }
                RunLog.w("并框防御：答案「${merged.answerText}」命中的选项「$onText」含其他选项文字，暂停防错点")
                DefenseCounters.mergedBoxPause.incrementAndGet()
                return FlowDecision.Pause(
                    "疑似OCR并框：命中选项含其他选项文字（点击可能落错行），请人工点选正确选项",
                    listOf("idx=${merged.optionIndex} $onText"),
                    stem = snapshot.stem, answerTexts = question.answerTexts
                )
            }
        }

        // 包含窃取检测（真机 q41 12:55 二次复现：C 行「一、二」被 rec 整行误读为「—」，
        // 答案「一、二」经包含通道命中 A 行「二」0.95 → 又错点成「二」）。
        // 规则：非精确命中的目标行**原文**若恰好等于题库另一个选项的原文，
        // 说明该行已被那个选项明确占用，答案不能靠包含偷它 → 保守 PAUSE 给出正确答案。
        // （q28 数字等价场景不受影响：C 误读「1」不等于任何题库选项原文，仍可命中。）
        // 原文比较而非归一化比较（真机 2026-12-02 18:25 q22 误报修复）：答案行「一、二」被
        // 读成「—、二」时，归一化剥掉「—、」后与选项「二」相同 → 旧判定把**已读出的答案行
        // 自己**当成被窃取目标，屏幕明明有正确答案却 PAUSE。原文「—、二」≠「二」即放行；
        // 真窃取场景（q41：目标行原文就是「二」）仍被拦住。
        if (question.type != com.local.quizassist.core.model.QuestionType.JUDGE) {
            val stolen = screenMatch.matches.firstOrNull { m ->
                if (m.score >= 0.999) return@firstOrNull false
                val on = TextNormalizer.normalizeOption(
                    snapshot.optionTexts.getOrElse(m.optionIndex) { "" }
                )
                val ansNorm = TextNormalizer.normalizeOption(m.answerText)
                // 只拦「行是答案的子串」方向（q41：行「二」⊂ 答案「一二」，且行恰为另一选项全文）；
                // 「答案是行的子串」（共同特征字段：答案「物品混放」⊂ 行「物品混放导致火灾」）
                // 是 OCR 截断的合法包含形态，由一对一分配处理，不能拦。
                if (on.isEmpty() || on == ansNorm || !ansNorm.contains(on)) return@firstOrNull false
                val raw = snapshot.options.getOrNull(m.optionIndex)?.text?.trim().orEmpty()
                question.options.any { bo ->
                    val bn = TextNormalizer.normalizeOption(bo.text)
                    bn.isNotEmpty() && bn != ansNorm && bo.text.trim() == raw
                }
            }
            if (stolen != null) {
                val onText = snapshot.optionTexts.getOrElse(stolen.optionIndex) { "" }
                RunLog.w("包含窃取防御：答案「${stolen.answerText}」拟点的「$onText」恰为题库其他选项原文，暂停防错点")
                DefenseCounters.stolenPause.incrementAndGet()
                return FlowDecision.Pause(
                    "疑似误读错位：目标选项与题库其他选项完全相同（答案行可能未被读出），请人工点选正确选项",
                    listOf("idx=${stolen.optionIndex} $onText"),
                    stem = snapshot.stem, answerTexts = question.answerTexts
                )
            }
        }

        return FlowDecision.Click(
            indices = screenMatch.optionIndices,
            stem = question.stem,
            score = match.score,
            answerTexts = question.answerTexts,
            letters = screenMatch.optionIndices
                .mapNotNull { snapshot.options.getOrNull(it)?.label }.joinToString("")
        )
    }

    /** 零命中反查结果：候选题 + 它与屏幕题干的字符相似度 */
    private data class FullBankRescue(val question: Question, val sim: Double)

    /**
     * 优化项3（题干匹配 v3.0）：零命中时的选项反查救援。
     *
     * 与 [rescueByScreenOptions] 的区别：后者是「题干已命中某题、但该题答案不在屏幕上」
     * 的候选池内再找；本函数处理题干三通道全灭（`match` 返回 null）的极端脏帧——
     * 遍历**全库**，筛「全部答案文字完整无歧义命中当前屏幕选项」的题，
     * 仅当全库唯一解且题干仍有基础字符交集（相似度 ≥[FlowPolicy.ZERO_HIT_STEM_SIM]）才采纳。
     *
     * 保守边界（宁可 Skip 不可错点）：
     * - 多个解 → 放弃（无法确定具体是哪道）；
     * - 无解 → 放弃；
     * - 题干相似度 <0.45（纯选项巧合，屏幕根本没这道题）→ 放弃。
     */
    private fun rescueByFullBankOptions(snapshot: ScreenSnapshot): FullBankRescue? {
        if (snapshot.optionTexts.isEmpty()) return null
        val screenNorm = TextNormalizer.normalize(snapshot.stem)
        if (screenNorm.isEmpty()) return null
        val solutions = matcher.allQuestions.mapNotNull { q ->
            val m = ScreenOptionMatcher.match(
                type = q.type,
                answerTexts = q.answerTexts,
                screenOptions = snapshot.optionTexts
            )
            if (!m.isComplete || m.conflict || m.optionIndices.isEmpty()) return@mapNotNull null
            val sim = com.local.quizassist.core.Similarity.lcsRatio(screenNorm, TextNormalizer.normalize(q.stem))
            if (sim < FlowPolicy.ZERO_HIT_STEM_SIM) return@mapNotNull null
            FullBankRescue(q, sim)
        }
        // 多个解或无解 → 不救援（保守 Skip）
        if (solutions.size != 1) return null
        val r = solutions.first()
        RunLog.i(
            "零命中反查救援：题干三通道全灭，但全库唯一「${r.question.stem.take(20)}」" +
                "答案完整命中屏幕选项（题干相似度 ${
                    String.format(java.util.Locale.US, "%.2f", r.sim)
                }）"
        )
        DefenseCounters.rescueZeroHit.incrementAndGet()
        return r
    }

    /** 救援结果：候选题 + 它与屏幕选项的匹配结果 */
    private data class Rescue(val question: Question, val match: ScreenMatchResult)

    /**
     * 候选救援：当前命中题的答案文字在屏幕上找不到时，用**全量候选**再找一遍
     * 「答案文字确实完整出现在屏幕上」的题。
     *
     * 背景（真机 q19 2026-11-29 16:57）：屏幕 4 个选项（休息室/巡检室/外操室/办公室）
     * 全部来自题库 id=158（MULTIPLE，答案 ABCD），但匹配器因题干被 OCR 截断 +
     * 共享法规长名，误选了 id=108（答案「2026.9.30」）→ 屏幕上没有该文字 → PAUSE。
     *
     * 屏幕选项是强过滤条件（比题干分数更可靠）：只有**唯一**候选的答案能完整对上屏幕选项时才采用，
     * 多个解或无解一律保持 PAUSE（保守，绝不乱点）。
     */
    private fun rescueByScreenOptions(
        snapshot: ScreenSnapshot,
        current: Question
    ): Rescue? {
        if (snapshot.optionTexts.isEmpty()) return null
        // 全量候选（不限题型）：preferType 可能是屏幕题型误判的结果，不能拿它当过滤条件
        val candidates = matcher.matchCandidates(
            snapshot.stem, limit = Int.MAX_VALUE, preferType = null
        )
        if (candidates.isEmpty()) return null

        val solutions = candidates.mapNotNull { c ->
            val m = ScreenOptionMatcher.match(
                type = c.question.type,
                answerTexts = c.question.answerTexts,
                screenOptions = snapshot.optionTexts
            )
            if (m.isComplete && !m.conflict && m.optionIndices.isNotEmpty()) {
                Rescue(c.question, m)
            } else {
                null
            }
        }
        // 多个解 → 无法确定，不救援（保守暂停）
        if (solutions.size != 1) return null
        val r = solutions.first()
        // 救援结果与当前题相同则无意义
        if (r.question.stem == current.stem) return null
        return r
    }
}
