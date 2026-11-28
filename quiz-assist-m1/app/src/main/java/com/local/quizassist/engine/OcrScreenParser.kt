package com.local.quizassist.engine

import com.local.quizassist.core.model.QuestionType
import com.local.quizassist.engine.model.Point
import com.local.quizassist.engine.model.ScreenOption
import com.local.quizassist.engine.model.ScreenSnapshot

/**
 * OCR 文本行 → 题目快照（纯 Kotlin，可 JVM 单测）。
 *
 * M3 兜底路径：当无障碍节点树拿不到题目文本（小程序未暴露 WebView 文本）时，
 * 用截屏 + ML Kit 识别文字行，再由本类解析出与节点路径**同构**的 ScreenSnapshot，
 * 下游匹配/决策逻辑完全复用。
 *
 * 与节点路径的差异：
 * - OCR 只有像素坐标，没有可点击节点 → ScreenOption.center 携带坐标，走手势点击；
 * - OCR 可能把「A.」「小于1秒」识别成两个文本块 → 需要合并；
 * - OCR 行可能带多余空格/换行 → 归一化时更激进。
 */
object OcrScreenParser {

    /** 一条 OCR 文本行：文字 + 屏幕中心坐标 */
    data class OcrLine(val text: String, val center: Point)

    private val submitConfirmKeys = listOf(
        "确认提交", "确定提交", "是否提交", "确认交卷", "确定交卷", "提交后不可", "确认要提交"
    )
    private val submitActionKeys = listOf("提交试卷", "交卷", "提交答卷", "提交答题")
    private val nextKeys = listOf("下一题", "下一道", "下题")
    private val prevKeys = listOf("上一题", "上一道")

    /**
     * 「下一题」按钮识别（OCR 路径翻页的唯一入口）。
     *
     * 真机实测：ML Kit 对简体页面会把「题」输出成繁体「題」，且对同一张图稳定复现
     * （简繁字形仅一笔之差，属引擎固有形近字混淆，无法从引擎侧根治）。
     * 「下」「一」简繁同形，因此**只看「下一」**，并要求行足够短（按钮文案 ≤6 字）：
     * - 排除「题」字，绕开简繁混淆；
     * - 短行约束防止误命中题干中恰好包含「下一（题）」的长行——
     *   一旦误命中，按钮坐标会落在题干上，点击就会点错位置。
     */
    private fun matchNextButton(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || t.length > 6) return false
        return t.contains("下一") || t.contains("下题") || t.lowercase().contains("next")
    }

    /** 「上一题」按钮（「下一题」的同行锚点）：同样只看简繁同形的「上一」 */
    private fun isPrevButton(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || t.length > 6) return false
        return t.contains("上一")
    }

    private val typeLabels = mapOf(
        "单选题" to QuestionType.SINGLE,
        "多选题" to QuestionType.MULTIPLE,
        "判断题" to QuestionType.JUDGE
    )

    /**
     * 导航按钮词（按长度优先匹配）。
     * 用于拆分「检测框把同一行的多个按钮并成一个文本块」的场景：
     * 合并行的坐标落在按钮间隙上，直接点击会点错；必须拆回独立行分别给坐标。
     */
    private val navTokens = listOf("提交试卷", "提交答卷", "提交答题", "上一题", "上一道", "下一题", "下一道", "交卷", "下题")

    /**
     * 若一行文本包含 ≥2 个**不同**导航按钮词，按出现位置拆成多段；
     * 返回 (段文本, 段中心相对水平位置 0..1)，否则 null。
     * 引擎侧据此把合并框还原为多条带坐标的行（任何引擎都可能遇到同行多按钮）。
     */
    fun splitMergedNavLine(text: String): List<Pair<String, Float>>? {
        // 找每个不同按钮词的首次出现位置
        val hits = mutableListOf<Pair<Int, String>>() // (start, token)
        for (token in navTokens) {
            val idx = text.indexOf(token)
            if (idx >= 0) hits.add(idx to token)
        }
        val distinctTokens = hits.map { it.second }.distinct()
        if (distinctTokens.size < 2) return null
        // 去除被更长词覆盖的命中（如「下题」命中于「下一题」内部）
        val kept = hits.filter { (start, token) ->
            hits.none { (s2, t2) ->
                t2 != token && s2 <= start && s2 + t2.length >= start + token.length
            }
        }.sortedBy { it.first }
        if (kept.map { it.second }.distinct().size < 2) return null
        val segments = mutableListOf<Pair<String, Float>>()
        for (i in kept.indices) {
            val segStart = kept[i].first
            val segEnd = if (i + 1 < kept.size) kept[i + 1].first else text.length
            val seg = text.substring(segStart, segEnd).trim()
            if (seg.isNotEmpty()) {
                val rel = (segStart + segEnd).toFloat() / 2f / text.length
                segments.add(seg to rel)
            }
        }
        return segments
    }

    private val yesTokens = setOf("对", "正确", "√")
    private val noTokens = setOf("错", "错误", "×", "否")

    private val optionWithSep = Regex("^\\s*([A-Fa-f])\\s*[.、．:：,，]\\s*(.+)$")
    private val optionWithSpace = Regex("^\\s*([A-Fa-f])\\s{1,}(.+)$")
    /**
     * 被误识的标签：`0A.` / `OB.` / `OC.`（单选圆圈被当成 0/O 粘在标签前）。
     * 真机实测 ML Kit 16.0.1 会这样输出；标签不可信会导致整个选项行被丢弃。
     */
    private val optionBadLabel = Regex("^\\s*[0OoQq]([A-Fa-f])\\s*[.、．:：,，]\\s*(.+)$")
    private val optionPrefixOnly = Regex("^\\s*(?:[0OoQq])?([A-Fa-f])\\s*[.、．:：,，]?\\s*$")
    /**
     * 题干题号前缀：1. / 1、/ 12．
     * 注意：不能包含「数字+冒号」形式，否则状态栏时间「21:03」会被误判为题号，
     * 导致选错题干（实测踩坑）。
     */
    private val stemNumberPrefix = Regex("^\\s*\\d{1,3}\\s*[.、．]\\s*\\S|^(?:\\s*\\d{1,3}\\s*[)）]\\s*\\S)")
    /**
     * 统计/计时数值：195、166:38:55。
     * 注意：题库实测存在**纯数字选项**（如「8」「40」「50」），
     * 因此只有「≥2 位数字」或「含冒号的计时器」才当作统计数值，
     * 单个数字仍需按选项处理，否则会丢掉合法选项。
     */
    private val statNumber = Regex("^\\s*(?:\\d{2,}(?:\\s*[:：]\\s*\\d+)?|\\d+\\s*[:：]\\s*\\d+)\\s*$")

    fun parse(lines: List<OcrLine>): ScreenSnapshot? {
        // ML Kit 的元素顺序**不保证自上而下**（实测选项的折行续行会被排到最前面），
        // 而选项/题干的解析依赖阅读顺序 → 统一按 (y, x) 排序后再解析。
        val cleaned = lines
            .map { it.copy(text = it.text.trim().replace(Regex("\\s+"), " ")) }
            .filter { it.text.isNotEmpty() }
            .sortedWith(
                // 行容差 20px：同一行的元素（字母块与其正文 y 常差几像素）必须挨在一起，行内按 x 排
                compareBy({ it.center.y / 20 }, { it.center.x })
            )
        if (cleaned.isEmpty()) return null

        // 「下一题」按钮坐标：必须与「上一题/提交试卷」锚点**同一行**才接受。
        // 真机实测教训：悬浮窗状态栏的短碎片（如「已点「下一题」但未…」被 ML Kit 拆分）
        // 也含「下一」，仅靠短行判断会把按钮坐标落到悬浮窗上——
        // 一次误点恰好落在「停止」按钮上，把练习停掉了。
        // 「上」「一」简繁同形，锚点与「下一」同样可靠；锚点缺失时不猜，直接不点。
        val anchorY = cleaned.firstOrNull { isPrevButton(it.text) }?.center?.y
            ?: cleaned.firstOrNull { it.text.contains("提交试卷") }?.center?.y
        val nextCenter = if (anchorY == null) null else
            cleaned.firstOrNull {
                matchNextButton(it.text) && kotlin.math.abs(it.center.y - anchorY) <= 60
            }?.center
        val hasNextButton = nextCenter != null
        val isSubmitScreen = cleaned.any { l -> submitConfirmKeys.any { l.text.contains(it) } }

        val options = mutableListOf<ScreenOption>()
        val stemCandidates = mutableListOf<OcrLine>()
        var pendingLabel: String? = null
        var pendingUnknownLabel = false
        /** 独立字母块（如「B.」）的坐标，用于正文缺失时保留空槽位 */
        var pendingCenter: Point? = null
        /** 最近加入的选项下标与首行 y：选项文字过长会折行，续行需要并回去 */
        var lastOptionIdx: Int? = null
        var lastOptionY: Int? = null

        /**
         * 把「只有字母、没等到正文」的槽位落库（正文为空）。
         * 真机实测：多选题某行正文被 OCR 整段漏掉（如「B.技术」只识别出「B.」），
         * 直接丢弃会让屏幕选项数与题库答案数对不上，决策器也就无法做集合补全推断。
         */
        fun materializePending() {
            val label = pendingLabel ?: return
            val center = pendingCenter
            if (center != null) {
                options += ScreenOption(options.size, "", label, "", center)
            }
            pendingLabel = null
            pendingCenter = null
        }

        for (line in cleaned) {
            val text = line.text

            // 1) 独立字母块
            val prefixOnly = optionPrefixOnly.matchEntire(text)
            if (prefixOnly != null && !isNav(text)) {
                // 上一个字母块没等到正文（正文被 OCR 整段漏掉）→ 保留空正文槽位，
                // 供决策器做「集合补全」推断；直接丢掉会让屏幕选项与题库答案对不上
                materializePending()
                pendingLabel = prefixOnly.groupValues[1].uppercase()
                pendingCenter = line.center
                continue
            }

            // 1b) 紧跟字母块的裸文字 → 合并
            // 说明：此时 pendingLabel != null 已确保上下文是选项，
            // 因此**不再排除统计数值**——题库实测存在纯数字选项（8/10/16/40 等）。
            if (pendingLabel != null && !isNav(text) && !isChrome(text)
                && text !in typeLabels.keys
                && parseOption(text) == null && text !in yesTokens && text !in noTokens) {
                options += ScreenOption(options.size, text, pendingLabel, text, line.center)
                lastOptionIdx = options.lastIndex
                lastOptionY = line.center.y
                pendingLabel = null
                continue
            }

            // 1c) 复选框行：多选题每行有方框，OCR 偶尔吞掉字母（「□.生命支持原则」）
            //     → 仍按选项处理，字母未知但文字可靠；否则该选项会被整条丢弃
            val letterless = letterlessOption.matchEntire(text)
            if (letterless != null && !isNav(text) && !isChrome(text)
                && text !in typeLabels.keys && letterless.groupValues[1].length >= 2) {
                val body = letterless.groupValues[1].trim()
                options += ScreenOption(options.size, body, pendingLabel, text, line.center)
                lastOptionIdx = options.lastIndex
                lastOptionY = line.center.y
                pendingLabel = null
                continue
            }

            // 1d) 独立的复选框行（字母和正文都在后续行）→ 记住状态，下一条裸文字按选项收
            if (decorationOnly.matchEntire(text) != null) {
                pendingLabel = null
                pendingUnknownLabel = true
                continue
            }
            if (pendingUnknownLabel) {
                pendingUnknownLabel = false
                if (!isNav(text) && !isChrome(text) && text !in typeLabels.keys
                    && parseOption(text) == null && text.length >= 2) {
                    options += ScreenOption(options.size, text, null, text, line.center)
                    continue
                }
            }

            // 2) 选项行
            val opt = parseOption(text)
            if (opt != null) {
                val (label, text2) = opt
                // 新选项带自己的字母且与待定字母不同 → 待定字母的正文确实缺失，保留空槽位
                if (pendingLabel != null && label != null && label != pendingLabel) materializePending()
                options += ScreenOption(options.size, text2, label ?: pendingLabel, text, line.center)
                lastOptionIdx = options.lastIndex
                lastOptionY = line.center.y
                pendingLabel = null
                pendingCenter = null
                continue
            }

            // 3) 判断题按钮
            if (text in yesTokens || text in noTokens) {
                options += ScreenOption(options.size, text, pendingLabel, text, line.center)
                lastOptionIdx = options.lastIndex
                lastOptionY = line.center.y
                pendingLabel = null
                continue
            }

            // 4) 页面框架文字（标题/统计/按钮/题型标签）
            if (isNav(text) || isChrome(text) || statNumber.matches(text)) {
                pendingLabel = null
                continue
            }

            // 4.5) 选项正文折行的续行：紧贴上一个选项下方（40~160px）、无字母的裸文字
            // 真机实测：长选项会折成两行（「…按照」+「0.2%提取」），
            // 续行丢了会让选项文字不完整，导致题库答案匹配不上。
            val prevIdx = lastOptionIdx
            val prevY = lastOptionY
            if (prevIdx != null && prevY != null && text.length >= 2
                && !isNav(text) && !isChrome(text) && text !in typeLabels.keys
            ) {
                val dy = line.center.y - prevY
                if (dy in 40..160) {
                    val prev = options[prevIdx]
                    options[prevIdx] = prev.copy(
                        text = (prev.text + text).trim(),
                        nodeText = (prev.nodeText + text)
                    )
                    lastOptionY = line.center.y
                    continue
                }
            }

            // 5) 题干候选
            stemCandidates += line
            pendingLabel = null
            pendingCenter = null
        }
        materializePending()

        val stemLine = pickStem(stemCandidates) ?: return null
        val type = inferType(stemLine.text, options, cleaned.map { it.text })

        return ScreenSnapshot(
            stem = stemLine.text,
            type = type,
            options = options,
            hasNextButton = hasNextButton,
            isSubmitScreen = isSubmitScreen,
            nextButtonCenter = nextCenter
        )
    }

    /** 题干选择：题号前缀优先，其次长度（OCR 坐标也用于日志） */
    private fun pickStem(candidates: List<OcrLine>): OcrLine? {
        // OCR 断行合并：占位符断行 + 句中换行（方案B，带行距证据）
        val merged = StemPostProcessor.mergeWrapped(candidates.map { it.text to it.center })
            .map { (t, p) -> OcrLine(t, p) }
        val meaningful = merged.filter { it.text !in typeLabels.keys }
        if (meaningful.isEmpty()) return null
        val numbered = meaningful.filter { stemNumberPrefix.containsMatchIn(it.text) }
        if (numbered.isNotEmpty()) return numbered.maxByOrNull { it.text.length }
        return meaningful.maxByOrNull { it.text.length }
    }

    private fun isNav(text: String): Boolean =
        prevKeys.any { text.startsWith(it) } || matchNextButton(text)

    private fun isChrome(text: String): Boolean {
        if (submitActionKeys.any { text.contains(it) }) return true
        if (typeLabels.keys.any { text == it }) return true
        if (text == "在线练习") return true
        if (text in setOf("总题目", "已完成", "未完成")) return true
        return false
    }

    private fun parseOption(text: String): Pair<String?, String>? {
        // 误识标签优先（0A. / OB. / OC.）——否则整行会被当成噪声丢弃
        optionBadLabel.find(text)?.let { return it.groupValues[1].uppercase() to it.groupValues[2].trim() }
        optionWithSep.find(text)?.let { return it.groupValues[1].uppercase() to it.groupValues[2].trim() }
        optionWithSpace.find(text)?.let { return it.groupValues[1].uppercase() to it.groupValues[2].trim() }
        return null
    }

    /**
     * 多选题每行前面有方框复选框，OCR 偶尔把**字母**吞掉：
     * 真机实测「□C.生命支持原则」→「□.生命支持原则」（C 丢失），
     * 于是该行既不匹配字母标签、也匹配不到选项正文 → 选项被整条丢弃，
     * 最终表现为「屏幕未找到答案文字：生命支持原则」（屏幕明明有 5 个选项）。
     *
     * 规则：复选框 + 分隔符、但没有字母的行 → 仍按选项处理（字母未知，文字可靠）。
     */
    private val letterlessOption = Regex(
        "^\\s*[○〇口囗□■●☐☑✓✔×※▪▫▢]?\\s*[.、．)）:：,，]\\s*(\\S.*)$"
    )

    /** 只有一个复选框/圆圈的独立行（字母与分隔符都在下一行的情况） */
    private val decorationOnly = Regex("^\\s*[○〇口囗□■●☐☑✓✔×※▪▫▢]+\\s*[.、．)）:：,，]?\\s*$")

    private fun inferType(stem: String, options: List<ScreenOption>, all: List<String>): QuestionType {
        for (t in all) typeLabels[t.trim()]?.let { return it }
        if (options.size == 2 && options.all { it.text in yesTokens || it.text in noTokens }) {
            return QuestionType.JUDGE
        }
        if (stem.contains("判断题")) return QuestionType.JUDGE
        if (stem.contains("多选题") || stem.contains("哪些") || stem.contains("下列选项中")
            || stem.contains("正确的有") || stem.contains("包括哪些")
            || stem.contains("有(   )") || stem.contains("正确的是")) return QuestionType.MULTIPLE
        return QuestionType.SINGLE
    }
}
