package com.local.quizassist.engine

import kotlin.math.roundToInt

/**
 * 题干文本后处理（纯 Kotlin，可 JVM 单测）。
 *
 * OCR 引擎常把一行题干在占位符处断成两行，例如：
 *   "1.在心肺复苏急救中推荐的每次吹气 时间为 ["
 *   "] 。 ( )"
 * 直接取最长行会得到残缺题干，导致与题库匹配失败（实测踩坑）。
 *
 * 这里做两件事：
 * 1. 合并被占位符/标点截断的续行；
 * 2. 去掉题干末尾多余的孤立标点残留。
 */
object StemPostProcessor {

    /** 以这些结尾的行，说明题干未完，后一行是续行 */
    private val incompleteTail = Regex("[\\[\\(\u3010\\{（【]$")

    /**
     * @param candidates 原始候选文本行（顺序即屏幕顺序）
     * @return 合并后的候选列表
     */
    fun merge(candidates: List<String>): List<String> {
        val out = mutableListOf<String>()
        for (raw in candidates) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            val prev = out.lastOrNull()
            if (prev != null && isContinuation(prev, line)) {
                out[out.lastIndex] = prev + line
                continue
            }
            out += line
        }
        return out
    }

    /** 判断 line 是否为 prev 的续行 */
    fun isContinuation(prev: String, line: String): Boolean {
        if (prev.isEmpty() || line.isEmpty()) return false
        // 独立短数字（统计卡数值，如「0」「195」）不是题干续行
        if (line.length <= 3 && line.all { it.isDigit() }) return false
        // 上一行以未闭合的占位符结尾
        if (incompleteTail.containsMatchIn(prev)) return true
        // 上一行以冒号结尾（列表型题干）
        if (prev.trimEnd().endsWith(":") || prev.trimEnd().endsWith("：")) return true
        // 续行以闭括号/右方括号开头，且上一行长度已接近题干长度
        if (line.startsWith("]") || line.startsWith("）") || line.startsWith(")")) return true
        return false
    }

    /** 句末标点：前行以其结尾说明句子已说完，下一行不是续行（方案B 防误并） */
    private val sentenceEnd = Regex("[。？！?!…]$")

    /**
     * 新题号前缀（优化项1，docs 题干匹配 v3.0）：`^\d+[.、．]` 任意位数 + 点号——
     * 带新题号的行不是续行，链式合并立即截断，防止两道题拼成一条。
     * 括号形态（1) / 12））仍限 1~3 位：4 位数字+括号是年份/编号而非题号。
     */
    private val numberPrefix = Regex("^\\s*\\d+\\s*[.、．]")
    private val numberPrefixParen = Regex("^\\s*\\d{1,3}\\s*[)）]")

    /** 选项字母前缀（A. / B、/ C:）——带字母标签的行按选项处理，不是题干续行 */
    private val letterPrefix = Regex("^\\s*[A-Fa-f]\\s*[.、．:：]")

    /**
     * 方案B（docs/ambiguous-hit5-investigation.md）：**句中换行**的题干续行合并。
     *
     * 真机 q48：题干折行为「48.电梯有下列哪些情形之一仍继续使用的，应」+「判定为重大事故隐患？」，
     * 前行以「应」结尾——旧的占位符/冒号/闭括号规则全部不命中，题干被截断成 17 字残段，
     * 放大同模板题的歧义。此方法在原规则之上追加几何证据：
     * 前行无句末标点 + 续行是裸文字（无题号/选项字母/复选框前缀、非纯数字）
     * + 续行紧贴前行下方（y 差 20~160px）→ 合并。
     *
     * @param lines (文本, 中心坐标) 按屏幕顺序
     * @return 合并后的 (文本, 坐标)——坐标取该段首行
     */
    fun mergeWrapped(lines: List<Pair<String, com.local.quizassist.engine.model.Point>>): List<Pair<String, com.local.quizassist.engine.model.Point>> =
        mergeWrappedBoxes(lines.map { WrapLine(it.first, it.second, null) })
            .map { it.text to it.center }

    /** 带左缘/框高证据的折行输入（ocr_v1.0：height 供题干顶部推算，未知传 null） */
    data class WrapLine(
        val text: String,
        val center: com.local.quizassist.engine.model.Point,
        val left: Int? = null,
        val height: Int? = null
    )

    /**
     * 优化项1（docs 题干匹配 v3.0）：带**左对齐校验**的折行合并。
     * 同段换行的各行左缘对齐（同一页边距），居中/右对齐元素（统计卡、按钮）
     * 左缘明显偏移 → 拒绝并入，从源头减少跨元素误并触发的并框 Pause。
     * 左缘未知（节点路径/旧调用方）时跳过该校验，行为与 [mergeWrapped] 一致。
     *
     * ocr_v1.0 项2：行距窗口相对行高化（0.5..4.0×medianH）——medianH=40（现机 1080p）
     * 时即原 20..160px 逐位复现，720p/2K 屏自动缩放。
     */
    fun mergeWrappedBoxes(lines: List<WrapLine>, medianH: Int = 40): List<WrapLine> {
        val out = mutableListOf<WrapLine>()
        // 上一「源行」的 y / 左缘（不是段落首行）——链式合并时隔差与对齐必须逐行相邻计算
        var lastY: Int? = null
        var lastLeft: Int? = null
        for (l in lines) {
            val line = l.text.trim()
            if (line.isEmpty()) continue
            val prev = out.lastOrNull()
            if (prev != null) {
                val anchorY = lastY ?: prev.center.y
                // 原占位符/冒号/闭括号规则（无几何要求，保持既有行为）
                if (isContinuation(prev.text, line)) {
                    out[out.lastIndex] = WrapLine(prev.text + line, prev.center, prev.left, prev.height)
                    lastY = l.center.y
                    lastLeft = l.left
                    continue
                }
                // 句中换行 + 行距证据 + 左对齐误差校验（优化项1）
                if (isMidSentenceWrap(prev.text, line, anchorY, l.center.y, medianH) &&
                    leftAligned(lastLeft, l.left)
                ) {
                    out[out.lastIndex] = WrapLine(prev.text + line, prev.center, prev.left, prev.height)
                    lastY = l.center.y
                    lastLeft = l.left
                    continue
                }
            }
            out += WrapLine(line, l.center, l.left, l.height)
            lastY = l.center.y
            lastLeft = l.left
        }
        return out
    }

    /** 左对齐误差容忍（px）：同段换行左缘实测差 <10px，取 40 容忍 OCR 框抖动 */
    const val LEFT_ALIGN_TOLERANCE_PX = 40

    /** 任一侧左缘未知 → 无几何证据，不拦截（保守放行，其余规则仍在） */
    fun leftAligned(prevLeft: Int?, left: Int?): Boolean =
        prevLeft == null || left == null || kotlin.math.abs(prevLeft - left) <= LEFT_ALIGN_TOLERANCE_PX

    /** 句中换行判定（保守：任一条件不满足即不合并，宁可留给截断容错通道） */
    fun isMidSentenceWrap(prev: String, line: String, prevY: Int, y: Int, medianH: Int = 40): Boolean {
        if (prev.isEmpty() || line.isEmpty()) return false
        // 前行以句末标点结尾 → 句子已说完
        if (sentenceEnd.containsMatchIn(prev.trimEnd())) return false
        // 续行必须是裸文字：无题号（优化项1：点号形态扩到任意位数）、无选项字母、无复选框/圆圈前缀、非纯数字
        if (numberPrefix.containsMatchIn(line)) return false
        if (numberPrefixParen.containsMatchIn(line)) return false
        if (letterPrefix.containsMatchIn(line)) return false
        if ("○〇口囗□■●☐☑✓✔".contains(line.first())) return false
        if (line.length <= 3 && line.all { it.isDigit() }) return false
        // 极短行不是题干续行——真机踩坑两例：
        //  ① 悬浮窗按钮「开始/继续/停止」(2字) 与状态词「已暂停」(3字) 不得并入题干；
        //  ② 但题干尾行「判定情形」(4字) 必须放行（P3，docs/judge-ambiguity-investigation.md 修复4）
        if (line.length < 4) return false
        // 面板统计行格式（「总题 4｜已答 3｜…」）：｜/| 分隔符只出现在悬浮窗统计，题干正文没有——
        // 面板未被遮罩剔除时防止链式并入（PanelMaskTest 回归）
        if (line.contains("｜") || line.contains("|")) return false
        // 几何：紧贴前行下方（与选项续行合并规则 4.5 同一行距证据体系；
        // ocr_v1.0 项2：0.5..4.0×medianH，medianH=40 时即原 20..160px）
        val gap = y - prevY
        return gap in (0.5f * medianH).roundToInt()..(4 * medianH)
    }
}
