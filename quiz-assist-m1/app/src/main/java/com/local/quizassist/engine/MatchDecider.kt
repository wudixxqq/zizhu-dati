package com.local.quizassist.engine

import com.local.quizassist.core.TextNormalizer
import com.local.quizassist.core.answer.ScreenOptionMatch
import com.local.quizassist.core.answer.ScreenOptionMatcher
import com.local.quizassist.core.matcher.QuestionMatcher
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
        val match = matcher.match(snapshot.stem, snapshot.type)
            ?: return FlowDecision.Skip

        // 命中多道难以区分的题目
        val question = if (match.ambiguous) {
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
                chosen.question
            } else if (maxHit >= 1 && winners.size == 1) {
                val chosen = candidates[winners.first()]
                RunLog.i(
                    "歧义消解：候选「${chosen.question.stem.take(24)}」答案命中 " +
                        "${maxHit}/${chosen.question.answerTexts.size}（其余候选命中更少），按它作答"
                )
                chosen.question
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

        return FlowDecision.Click(
            indices = screenMatch.optionIndices,
            stem = question.stem,
            score = match.score,
            answerTexts = question.answerTexts,
            letters = screenMatch.optionIndices
                .mapNotNull { snapshot.options.getOrNull(it)?.label }.joinToString("")
        )
    }
}
