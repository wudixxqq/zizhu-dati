package com.local.quizassist.engine

import com.local.quizassist.core.model.QuestionType
import com.local.quizassist.engine.model.ScreenOption
import com.local.quizassist.engine.model.ScreenSnapshot

/**
 * 无障碍节点文本 → 题目快照（纯 Kotlin，可 JVM 单测）。
 *
 * M2 走「节点文本路径」：微信小程序 WebView 的文本常以节点形式暴露，
 * 直接取节点 text/contentDescription 即可，免 OCR、零误差。
 * OCR 兜底（M3）产出同样结构的 ScreenSnapshot 后，可复用下游全部逻辑。
 *
 * ── 真实页面适配（依据微信小程序「在线练习」页截图）────────────────────
 * 页面上同时存在：
 *   标题「在线练习」、统计卡「总题目/195/已完成/0/未完成/195」、计时器「166:38:55」
 *   题型标签「单选题」、题干「1.在心肺复苏急救中推荐的每次吹气时间为[ ]。( )」
 *   选项「A. 小于1秒」、按钮「上一题 / 提交试卷 / 下一题」
 *
 * 因此解析采取「分区打分」而非「取最长文本」：
 *  1. 先按正则硬分类出选项行 / 按钮行 / 统计数字行；
 *  2. 剩余文本里用「题号前缀 + 长度」综合选出题干；
 *  3. 「提交试卷」按钮每页常驻，**不能**当作提交页标志，
 *     只有出现「确认提交/交卷/确定」等确认态文案才算提交页。
 */
object NodeScreenParser {

    /** 提交确认态文案——只有这些才代表真正进入「提交」流程 */
    private val submitConfirmKeys = listOf(
        "确认提交", "确定提交", "是否提交", "确认交卷", "确定交卷", "提交后不可", "确认要提交"
    )
    /** 交卷类动作（常驻按钮，不作为停止判据，仅用于禁止点击） */
    private val submitActionKeys = listOf("提交试卷", "交卷", "提交答卷", "提交答题")
    private val nextKeys = listOf("下一题", "下一道", "next", "下题")
    private val prevKeys = listOf("上一题", "上一道", "prev")

    private val typeLabels = mapOf(
        "单选题" to QuestionType.SINGLE,
        "多选题" to QuestionType.MULTIPLE,
        "判断题" to QuestionType.JUDGE
    )

    private val yesTokens = setOf("对", "正确", "√", "是")
    private val noTokens = setOf("错", "错误", "×", "否")

    /** 选项行：A. xxx / A、xxx / A: xxx（字母 + 分隔符 + 文字） */
    private val optionWithSep = Regex("^\\s*([A-Fa-f])\\s*[.、．:：,，]\\s*(.+)$")
    /** 选项行：A xxx（字母 + 空白 + 文字，无分隔符） */
    private val optionWithSpace = Regex("^\\s*([A-Fa-f])\\s{1,}(.+)$")
    /** 独立字母节点：「A.」「A、」「A」——部分 WebView 把字母与文字拆成两个节点 */
    private val optionPrefixOnly = Regex("^\\s*([A-Fa-f])\\s*[.、．:：,，]?\\s*$")
    /** 题干题号前缀：1. / 1、/ 12． */
    /**
     * 题干题号前缀：1. / 1、/ 12．
     * 注意：不能包含「数字+冒号」形式，否则状态栏时间「21:03」会被误判为题号，
     * 导致选错题干（实测踩坑）。要求分隔符后必须跟内容或空格。
     */
    private val stemNumberPrefix = Regex("^\\s*\\d{1,3}\\s*[.、．]\\s*\\S|^(?:\\s*\\d{1,3}\\s*[)）]\\s*\\S)")
    /**
     * 统计/计时数值：195、166:38:55。
     * 注意：题库实测存在**纯数字选项**（如「8」「40」「50」），
     * 因此只有「≥2 位数字」或「含冒号的计时器」才当作统计数值，
     * 单个数字仍需按选项处理，否则会丢掉合法选项。
     */
    private val statNumber = Regex("^\\s*(?:\\d{2,}(?:\\s*[:：]\\s*\\d+)?|\\d+\\s*[:：]\\s*\\d+)\\s*$")

    /**
     * @param lines 无障碍节点文本集合（按屏幕阅读顺序）
     */
    fun parse(lines: List<String>): ScreenSnapshot? {
        val cleaned = lines.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleaned.isEmpty()) return null

        val hasNextButton = cleaned.any { line -> nextKeys.any { line.contains(it, ignoreCase = true) } }
        // 提交页判定：只看确认态文案，不看常驻的「提交试卷」按钮
        val isSubmitScreen = cleaned.any { line ->
            submitConfirmKeys.any { line.contains(it) }
        }

        val options = mutableListOf<ScreenOption>()
        val stemCandidates = mutableListOf<String>()
        var pendingLabel: String? = null // 待合并的独立字母节点

        for (line in cleaned) {
            // 1) 独立字母节点 → 暂存，等下一个文本节点合并
            val prefixOnly = optionPrefixOnly.matchEntire(line)
            if (prefixOnly != null && !isNavigation(line)) {
                pendingLabel = prefixOnly.groupValues[1].uppercase()
                continue
            }

            // 1b) 紧跟独立字母节点的裸文字 → 合并为该选项
            // 说明：pendingLabel != null 已确保上下文是选项，
            // 因此**不再排除统计数值**——题库实测存在纯数字选项（8/10/16/40 等）。
            if (pendingLabel != null && !isNavigation(line) && !isButton(line)
                && line !in typeLabels.keys
                && parseOption(line) == null && line !in yesTokens && line !in noTokens) {
                options += ScreenOption(options.size, line, pendingLabel, line)
                pendingLabel = null
                continue
            }

            // 2) 选项行
            val opt = parseOption(line)
            if (opt != null) {
                val (label, text) = opt
                options += ScreenOption(options.size, text, label ?: pendingLabel, line)
                pendingLabel = null
                continue
            }

            // 3) 判断题按钮（无字母前缀）
            if (line in yesTokens || line in noTokens) {
                options += ScreenOption(options.size, line, pendingLabel, line)
                pendingLabel = null
                continue
            }

            // 4) 按钮 / 统计 / 标题 → 不是题干
            if (isNavigation(line) || isButton(line) || statNumber.matches(line)) {
                pendingLabel = null
                continue
            }

            // 5) 其余作为题干候选
            stemCandidates += line
            pendingLabel = null
        }

        val stem = pickStem(stemCandidates) ?: return null
        val type = inferType(stem, options, cleaned)

        return ScreenSnapshot(
            stem = stem,
            type = type,
            options = options,
            hasNextButton = hasNextButton,
            isSubmitScreen = isSubmitScreen
        )
    }

    /** 从候选里挑题干：题号前缀优先，其次长度；排除题型标签本身 */
    private fun pickStem(candidates: List<String>): String? {
        if (candidates.isEmpty()) return null
        // OCR 断行合并（题干可能在占位符处换行）
        val merged = StemPostProcessor.merge(candidates)
        val meaningful = merged.filter { it !in typeLabels.keys }
        if (meaningful.isEmpty()) return null

        // 1) 带题号前缀的优先（平台题干几乎都带「1.」）
        val numbered = meaningful.filter { stemNumberPrefix.containsMatchIn(it) }
        if (numbered.isNotEmpty()) {
            return numbered.maxByOrNull { it.length }!!
        }
        // 2) 否则取最长（题干显著长于标题/标签）
        return meaningful.maxByOrNull { it.length }
    }

    private fun isNavigation(line: String): Boolean {
        val l = line.trim()
        return prevKeys.any { l.equals(it, ignoreCase = true) || l.startsWith(it) } ||
            nextKeys.any { l.equals(it, ignoreCase = true) || l.startsWith(it) }
    }

    private fun isButton(line: String): Boolean {
        val l = line.trim()
        if (submitActionKeys.any { l.contains(it) }) return true
        if (typeLabels.keys.any { l == it }) return true
        if (l == "在线练习") return true
        if (l in setOf("总题目", "已完成", "未完成")) return true
        // 微信小程序胶囊菜单/顶栏装饰文案（Android 17 新机实测：WebView 未暴露题目文本，
        // 仅采到 [更多, 关闭] 两个节点，「更多」被误当题干导致 OCR 兜底永不触发）
        if (l in setOf("更多", "关闭")) return true
        return false
    }

    private fun parseOption(line: String): Pair<String?, String>? {
        optionWithSep.find(line)?.let { return it.groupValues[1].uppercase() to it.groupValues[2].trim() }
        optionWithSpace.find(line)?.let { return it.groupValues[1].uppercase() to it.groupValues[2].trim() }
        return null
    }

    private fun inferType(stem: String, options: List<ScreenOption>, all: List<String>): QuestionType {
        // 1) 页面存在题型标签节点时直接采用
        for (line in all) {
            typeLabels[line.trim()]?.let { return it }
        }
        // 2) 判断题：仅两个对/错选项
        if (options.size == 2 && options.all { it.text in yesTokens || it.text in noTokens }) {
            return QuestionType.JUDGE
        }
        // 3) 题干关键词
        if (stem.contains("判断题")) return QuestionType.JUDGE
        if (stem.contains("多选题") || stem.contains("哪些") || stem.contains("下列选项中")
            || stem.contains("正确的有") || stem.contains("包括哪些")
            || stem.contains("有(   )") || stem.contains("正确的是")) return QuestionType.MULTIPLE
        return QuestionType.SINGLE
    }
}
