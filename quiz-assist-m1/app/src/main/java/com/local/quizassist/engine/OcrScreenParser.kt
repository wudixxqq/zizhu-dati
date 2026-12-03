package com.local.quizassist.engine

import com.local.quizassist.core.model.QuestionType
import com.local.quizassist.engine.model.Point
import com.local.quizassist.engine.model.ScreenOption
import com.local.quizassist.engine.model.ScreenSnapshot
import kotlin.math.roundToInt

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

    /**
     * 一条 OCR 文本行：文字 + 屏幕中心坐标
     * （优化项1 v3.0：left=检测框左缘 x，供折行左对齐校验；
     * ocr_v1.0 项1/项2：height=检测框高度 px，供中位行高与顶部锚点缓冲计算）。
     */
    data class OcrLine(
        val text: String,
        val center: Point,
        val left: Int? = null,
        val height: Int? = null
    )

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

    /** 选项标签（字母+分隔符）——供内嵌拆分与测试复用 */
    private val embeddedLabel = Regex("([A-Fa-f])\\s*[.、．:：]")

    /**
     * 拆分「行内内嵌下一个选项标签」的合并文本行（P0，docs/option-conflict-investigation.md）。
     *
     * 两种安全拆分形态（其余一律不拆，防误伤）：
     * ① 行首仅标点 + 首个标签：`]C.快开门式…`（B 折行尾与 C 首行被 DB 并框）；
     *    且该标签字母必须是 B~F（A 永远是行首标签，不作续接拆分）。
     * ② 行内出现**相邻字母序**标签串：`B.争取时间C.生命支持`（横向并框）。
     *
     * 防误伤要点：标签前一个字符必须是字母/数字（如 "CD.光盘"、"1-2秒。"）则不视为选项标签；
     * 时间/编号类 "12:30"、"3." 不含 A-F 字母标签，天然不命中。
     *
     * @return 拆分后的段列表（≥2 段），无需拆分返回 null
     */
    fun splitEmbeddedOptionLabels(text: String): List<String>? {
        val ms = embeddedLabel.findAll(text)
            .filter { m ->
                // 标签字母前若紧邻 ASCII 字母/数字，则是单词/编号内部（CD.、0A.）而非选项标签；
                // 汉字前缀（「原则C.」）不算——isLetterOrDigit 会把汉字判为字母，必须显式限定 ASCII
                val start = m.range.first
                start == 0 || !(text[start - 1] in 'a'..'z' || text[start - 1] in 'A'..'Z' || text[start - 1] in '0'..'9')
            }
            .map { it.range.first to it.groupValues[1].uppercase() }
            .toList()
        if (ms.isEmpty()) return null
        val points = sortedSetOf<Int>()
        // 形态①：首个标签前只有标点（无字母数字）
        val first = ms[0]
        if (first.first > 0 && first.second.single() in 'B'..'F' &&
            text.substring(0, first.first).none { it.isLetterOrDigit() }
        ) {
            points.add(first.first)
        }
        // 形态②：连续字母序标签（B→C、C→D…）出现在行内
        for (i in 1 until ms.size) {
            val a = ms[i - 1].second.single(); val b = ms[i].second.single()
            if (b - a == 1 && ms[i].first > 0) points.add(ms[i].first)
        }
        if (points.isEmpty()) return null
        val segs = mutableListOf<String>()
        var from = 0
        for (p in points) {
            if (p > from) { segs.add(text.substring(from, p).trim()); from = p }
        }
        segs.add(text.substring(from).trim())
        return if (segs.size >= 2 && segs.all { it.isNotEmpty() } &&
            segs.drop(1).all { embeddedLabel.containsMatchIn(it) }
        ) segs else null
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
     * 复选框误读成任意数字粘在标签前：真机 q46（2026-11-28 14:44）PP-OCR 把 ◯ 读成「7」，
     * 输出「7A. 观光列车的牵引连接装置…」，既有混淆集 [0OoQq] 不覆盖 → 选项行整条被丢，
     * 表现为「屏幕未找到答案文字」（文字明明在屏上）。
     * 只接受「单个数字 + 字母 + **分隔符必须有**」——「1A栋建筑」这类无分隔符的正文不会被误伤。
     */
    private val optionDigitLabel = Regex("^\\s*(\\d)([A-Fa-f])\\s*[.、．:：,，]\\s*(.+)$")
    /** 同上形态的独立字母块（正文缺失）：「7A.」独占一行 */
    private val optionDigitPrefixOnly = Regex("^\\s*\\d([A-Fa-f])\\s*[.、．:：,，]\\s*$")
    /**
     * 优化项6（题干匹配 v3.0）：括号包裹的选项标签 `（A）文字` / `(B) 文字` / `[C]文字`。
     * 部分平台/OCR 以括号形态输出标签——不剥离会让字母混进选项正文，
     * 归一化后「a小于1秒」与题库答案「小于1秒」包含关系仍成立，但「（A）对」→「a对」
     * 会让判断题同义词精确档失效，且污染并框/窃取防御的原文比较。
     */
    private val optionBracketLabel =
        Regex("^\\s*[（(\\[]\\s*([A-Fa-f])\\s*[)）\\]]\\s*[.、．:：,，]?\\s*(\\S.*)$")
    /** 括号标签独占一行（正文在下一行）：「（B）」 */
    private val optionBracketPrefixOnly = Regex("^\\s*[（(\\[]\\s*([A-Fa-f])\\s*[)）\\]]\\s*$")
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

    /**
     * ocr_v1.0 项2：本帧有效文字框高度中位数（px）。
     * 兜底 40 = 现机 1080p 实测行高——所有几何阈值按 medianH=40 逐位复现现值，
     * 高度未知（节点路径/旧调用方全 null）时行为与改前完全一致。
     */
    fun medianBoxHeight(lines: List<OcrLine>): Int {
        val hs = lines.mapNotNull { it.height }.filter { it in 8..400 }.sorted()
        if (hs.isEmpty()) return 40
        return hs[hs.size / 2]
    }

    /**
     * ocr_v1.0 项1：带顶部动态锚点的解析入口。
     * anchorStemTopY = 已学习的题干首行顶部 y（首题有效点击后锁定）。
     * 屏蔽线 cutoffY = anchor − max(50, 1.2×medianH)——向上留缓冲，
     * 只丢弃 centerY < cutoffY 的检测框（状态栏/标题栏/倒计时噪声）。
     * 安全阀（防误杀）：屏蔽后解析不出有效题干 → 放行全框重解析，
     * 调用方检测到返回的 stemTopY 高于锚点线即重置锚点重新学习。
     */
    fun parse(lines: List<OcrLine>, anchorStemTopY: Int? = null): ScreenSnapshot? {
        val medianH = medianBoxHeight(lines)
        if (anchorStemTopY != null) {
            val cutoffY = (anchorStemTopY -
                maxOf(50, (1.2f * medianH).roundToInt())).coerceAtLeast(0)
            val kept = lines.filter { it.center.y >= cutoffY }
            if (kept.size >= 2) {
                parseInternal(kept, medianH)?.let { if (it.stem.isNotBlank()) return it }
            }
            // 截止线以下无有效题干：放行全框（保守——宁可带噪也不丢题）
        }
        return parseInternal(lines, medianH)
    }

    private fun parseInternal(lines: List<OcrLine>, medianH: Int): ScreenSnapshot? {
        // ocr_v1.0 项2：同行聚类容差相对行高化（0.5×medianH，medianH=40 时即原 20px）
        val rowTol = maxOf(8, (0.5f * medianH).roundToInt())
        // ML Kit 的元素顺序**不保证自上而下**（实测选项的折行续行会被排到最前面），
        // 而选项/题干的解析依赖阅读顺序 → 统一按 (y, x) 排序后再解析。
        val sorted = lines
            .map { it.copy(text = it.text.trim().replace(Regex("\\s+"), " ")) }
            .filter { it.text.isNotEmpty() }
            .sortedWith(
                // 行容差随分辨率自适应：同一行的元素（标签块与其正文 y 常差几像素）必须挨在一起，行内按 x 排
                compareBy({ it.center.y / rowTol }, { it.center.x })
            )
        // P0（docs/option-conflict-investigation.md）：拆分「内嵌新选项标签」的 OCR 合并框——
        // 真机 q69：B 选项折行尾「”」与 C 首行被 DB 并框，rec 输出 "]C.快开…"，
        // 不拆分则续行合并规则会把 C 吞进 B → 一条污染选项命中两个答案 → conflict PAUSE。
        val cleaned = ArrayList<OcrLine>(sorted.size)
        for (l in sorted) {
            val segs = splitEmbeddedOptionLabels(l.text)
            if (segs == null) {
                cleaned.add(l)
            } else {
                segs.forEachIndexed { i, s ->
                    if (s.isNotEmpty()) {
                        // 纵向并框启发：尾段位于合并框下半部，按行距下移；
                        // 横向并框（同行两选项）时 x 不变仅拆文本，坐标误差可接受
                        cleaned.add(OcrLine(s, if (i == 0) l.center else Point(l.center.x, l.center.y + 40 * i), if (i == 0) l.left else null, if (i == 0) l.height else null))
                    }
                }
            }
        }
        if (cleaned.isEmpty()) return null

        // 「下一题」按钮坐标：必须与「上一题/提交试卷」锚点**同一行**才接受。
        // 真机实测教训：悬浮窗状态栏的短碎片（如「已点「下一题」但未…」被 ML Kit 拆分）
        // 也含「下一」，仅靠短行判断会把按钮坐标落到悬浮窗上——
        // 一次误点恰好落在「停止」按钮上，把练习停掉了。
        // 「上」「一」简繁同形，锚点与「下一」同样可靠；锚点缺失时不猜，直接不点。
        val anchorY = cleaned.firstOrNull { isPrevButton(it.text) }?.center?.y
            ?: cleaned.firstOrNull { it.text.contains("提交试卷") }?.center?.y
        // ocr_v1.0 项2：导航行带容差相对行高化（1.5×/1.125×medianH，40 时即原 60/45px）
        val nextBand = (1.5f * medianH).roundToInt()
        val navBand = (1.125f * medianH).roundToInt()
        val nextCenter = if (anchorY == null) null else
            cleaned.firstOrNull {
                matchNextButton(it.text) && kotlin.math.abs(it.center.y - anchorY) <= nextBand
            }?.center
        val hasNextButton = nextCenter != null
        val isSubmitScreen = cleaned.any { l -> submitConfirmKeys.any { l.text.contains(it) } }

        val options = mutableListOf<ScreenOption>()
        val stemCandidates = mutableListOf<OcrLine>()
        var pendingLabel: String? = null
        var pendingUnknownLabel = false
        /** 独立字母块（如「B.」）的坐标，用于正文缺失时保留空槽位 */
        var pendingCenter: Point? = null
        /**
         * 每个选项当前的底部 y（续行合并后下移）：选项文字过长会折行，续行需要并回去。
         * ocr_v1.0 项4.1：由「单一最近选项跟踪器」升级为按选项下标记账——
         * 双列并排选项时右列不再覆盖左列状态，左列折行续行不会被错拼到右列末尾。
         */
        val optBottom = HashMap<Int, Int>()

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

            // 0) 导航行碎片防御（真机 q90 2026-11-28 12:07：「上一题」按钮被 OCR 误读成
            //    「F」+「题」两个碎片，「F」命中独立字母块规则 → 「题」被登记为第 5 个
            //    幻影选项，坐标正落在蓝色导航按钮上 → 点前选中校验误判 SELECTED → 误报暂停）。
            //    导航行带（锚点 ±45px）内、本身不是导航/框架关键词的行一律按按钮碎片丢弃。
            if (anchorY != null && kotlin.math.abs(line.center.y - anchorY) <= navBand &&
                !isNav(text) && !isChrome(text) && text.length <= 2 &&
                text.none { it in ".、．:：,，" }
            ) {
                continue
            }

            // 1) 独立字母块（含数字粘连形态「7A.」——真机 q46 复选框误读成数字；
            //    优化项6 追加括号形态「（B）」）
            val prefixOnly = optionPrefixOnly.matchEntire(text)
            val digitPrefix = if (prefixOnly == null) optionDigitPrefixOnly.matchEntire(text) else null
            val bracketPrefix =
                if (prefixOnly == null && digitPrefix == null) optionBracketPrefixOnly.matchEntire(text) else null
            if ((prefixOnly != null || digitPrefix != null || bracketPrefix != null) && !isNav(text)) {
                // 上一个字母块没等到正文（正文被 OCR 整段漏掉）→ 保留空正文槽位，
                // 供决策器做「集合补全」推断；直接丢掉会让屏幕选项与题库答案对不上
                materializePending()
                pendingLabel = (
                    prefixOnly?.groupValues?.get(1)
                        ?: digitPrefix?.groupValues?.get(1)
                        ?: bracketPrefix!!.groupValues[1]
                    ).uppercase()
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
                optBottom[options.lastIndex] = line.center.y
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
                optBottom[options.lastIndex] = line.center.y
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
                optBottom[options.lastIndex] = line.center.y
                pendingLabel = null
                pendingCenter = null
                continue
            }

            // 3) 判断题按钮
            if (text in yesTokens || text in noTokens) {
                options += ScreenOption(options.size, text, pendingLabel, text, line.center)
                optBottom[options.lastIndex] = line.center.y
                pendingLabel = null
                continue
            }

            // 4) 页面框架文字（标题/统计/按钮/题型标签）
            if (isNav(text) || isChrome(text) || statNumber.matches(text)) {
                pendingLabel = null
                continue
            }

            // 4.5) 选项正文折行的续行：紧贴某个选项下方（1.0..4.0×medianH）、无字母的裸文字
            // 真机实测：长选项会折成两行（「…按照」+「0.2%提取」），
            // 续行丢了会让选项文字不完整，导致题库答案匹配不上。
            // ocr_v1.0 项4.1：改为扫描全部选项取最近邻（竖向间距优先、并列取水平 x 最近）——
            // 双列并排版式下右列不再吞掉左列的折行续行；单列时最近即最后选项，行为与旧版一致。
            if (text.length >= 2 && !isNav(text) && !isChrome(text) && text !in typeLabels.keys) {
                var bestIdx = -1
                var bestDy = Int.MAX_VALUE
                var bestDx = Int.MAX_VALUE
                for (i in options.indices) {
                    val c = options[i].center ?: continue
                    val bottom = optBottom[i] ?: c.y
                    val dy = line.center.y - bottom
                    if (dy < medianH || dy > 4 * medianH) continue
                    val dx = kotlin.math.abs(c.x - line.center.x)
                    if (dy < bestDy || (dy == bestDy && dx < bestDx)) {
                        bestIdx = i; bestDy = dy; bestDx = dx
                    }
                }
                if (bestIdx >= 0) {
                    val prev = options[bestIdx]
                    options[bestIdx] = prev.copy(
                        text = (prev.text + text).trim(),
                        nodeText = (prev.nodeText + text)
                    )
                    optBottom[bestIdx] = line.center.y
                    continue
                }
            }

            // 5) 题干候选
            stemCandidates += line
            pendingLabel = null
            pendingCenter = null
        }
        materializePending()

        // 同行同文去重（真机 2026-11-29 13:56 日志成片出现「[8,8] [24,24] [源头,源头] [二,二]」：
        // ROI/投影兜底把同一物理选项行补成第二条相同文本 → 选中校验重复扫描同一圆点，
        // 点前/点后校验把成对条目当成「多个非目标被选中」→ 误报触摸错位暂停）
        val deduped = ArrayList<ScreenOption>(options.size)
        for (o in options) {
            val sameRow = deduped.lastOrNull { a ->
                a.center != null && o.center != null &&
                    kotlin.math.abs(a.center!!.y - o.center!!.y) <= FlowPolicy.SAME_ROW_DY_PX
            }
            val body = com.local.quizassist.core.TextNormalizer.normalizeOption(o.text)
            if (sameRow != null && body.isNotEmpty() &&
                body == com.local.quizassist.core.TextNormalizer.normalizeOption(sameRow.text)
            ) continue
            deduped.add(o)
        }
        val finalOptions = deduped.mapIndexed { i, o -> o.copy(index = i) }

        val stemLine = pickStem(stemCandidates, medianH) ?: return null
        val type = inferType(stemLine.text, finalOptions, cleaned.map { it.text })
        // ocr_v1.0 项1：题干首行顶部 y（框高未知按中位行高推算）——供主循环学习顶部锚点
        val stemTopY = stemLine.center.y - (stemLine.height ?: medianH) / 2

        return ScreenSnapshot(
            stem = stemLine.text,
            type = type,
            options = finalOptions,
            hasNextButton = hasNextButton,
            isSubmitScreen = isSubmitScreen,
            nextButtonCenter = nextCenter,
            stemTopY = stemTopY
        )
    }

    /** 题干选择：题号前缀优先，其次长度（OCR 坐标也用于日志） */
    private fun pickStem(candidates: List<OcrLine>, medianH: Int): OcrLine? {
        // OCR 断行合并：占位符断行 + 句中换行（方案B，带行距证据；
        // 优化项1：携带检测框左缘做左对齐校验 + 任意位数新题号截断；
        // ocr_v1.0 项2：行距窗口按本帧中位行高缩放）
        val merged = StemPostProcessor.mergeWrappedBoxes(
            candidates.map { StemPostProcessor.WrapLine(it.text, it.center, it.left, it.height) },
            medianH
        ).map { OcrLine(it.text, it.center, it.left, it.height) }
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
        // 优化项6：括号标签形态（（A）/ (B) / [C]）优先剥离，防止字母混进选项正文
        optionBracketLabel.find(text)?.let { return it.groupValues[1].uppercase() to it.groupValues[2].trim() }
        // 误识标签优先（0A. / OB. / OC.）——否则整行会被当成噪声丢弃
        optionBadLabel.find(text)?.let { return it.groupValues[1].uppercase() to it.groupValues[2].trim() }
        // 数字粘连标签（7A. / 2B.，分隔符必须有）——真机 q46 复选框误读成「7」
        optionDigitLabel.find(text)?.let { return it.groupValues[2].uppercase() to it.groupValues[3].trim() }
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
        // 复选框标记：多选题每行前有方框（□■☐☑✓✔），单选是圆圈（○〇●）。
        // 真机 q19（2026-11-29）：题干无「哪些/多选题」等特征词 → 误判 SINGLE，
        // 把题库里的多选真题挡在候选池外 → 答了另一道共享法规长名的单选题。
        // 标记被 OCR 读出来时按标记判型（比题干关键词更可靠）。
        val boxMarked = all.any { line -> boxMarker.contains(line.trimStart().firstOrNull() ?: ' ') }
        if (boxMarked) return QuestionType.MULTIPLE
        if (stem.contains("多选题") || stem.contains("哪些") || stem.contains("下列选项中")
            || stem.contains("正确的有") || stem.contains("包括哪些")
            || stem.contains("有(   )") || stem.contains("正确的是")) return QuestionType.MULTIPLE
        return QuestionType.SINGLE
    }

    /** 多选题复选框标记字符（方框类） */
    private val boxMarker = "□■☐☑✓✔▣▢▤"
}
