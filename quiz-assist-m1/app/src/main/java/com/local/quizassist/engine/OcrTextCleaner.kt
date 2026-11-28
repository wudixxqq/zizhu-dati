package com.local.quizassist.engine

/**
 * OCR 输出通用后处理（纯 Kotlin，可 JVM 单测）。
 *
 * 各 OCR 引擎的原始输出都带有共性噪声：
 * - **符号噪声行**：单选圆圈 ○、勾选框被识别成独立行（如「G〇O」「Eo5 c c2」）
 * - **行首装饰符**：选项行前粘连的圆圈字符
 * - **中文逐字空格**：部分引擎输出「在 心 肺 复 苏」
 * - **字母大小写误识**：选项标签 `C.` 被识成 `c.`
 *
 * 本类做与引擎无关的清洗，供任意 OCR 引擎接入时复用。
 */
object OcrTextCleaner {

    /** 只含符号、几乎无有效内容的噪声行 */
    private val noiseOnly = Regex("^[^\\p{L}\\p{N}]+$")

    /**
     * 行首装饰符剥离。
     *
     * 实测 Tesseract 会把单选圆圈识别成「G〇O」「Eo5」「〇」等再拼到选项行前，
     * 因此不能只剥符号——需要把「选项标签(A-F + 分隔符)」之前的**所有**内容都去掉。
     * 实现：定位行首第一个形如 `X.` / `X、` 的位置（X 为 A-F），截掉其之前的部分。
     */
    private val optionLabelStart = Regex("[A-Fa-f]\\s*[.、．:：,]")

    /** 已知噪声字符集（圆圈/方框/勾选等） */
    private val decorationChars = "○〇口囗□■●☐☑✓✔√×★☆♦◆◊⬜⬛■□▪▫※"

    /**
     * 判断是否为「短碎屑」形态：若干个 ≤3 字符的短 token 以空格分隔。
     * 例：「Eo5 c c2」「G0O」「a1 b2」→ true；「在线练习」→ false（无空格分隔多 token）
     */
    private fun isShortDebris(line: String): Boolean {
        val tokens = line.split(' ').filter { it.isNotBlank() }
        if (tokens.size < 2) return false
        if (tokens.size > 4) return false
        return tokens.all { it.length <= 3 && it.any { it.isLetterOrDigit() } }
    }

    /**
     * 剥离行首装饰符：截掉第一个选项标签之前的噪声内容。
     * 仅当标签之前的内容不含「正常文字」时才剥离，避免误伤 "A. 选项" 这类正常行。
     */
    fun stripLeadingDecoration(line: String): String {
        val m = optionLabelStart.find(line) ?: return line
        if (m.range.first == 0) return line
        val prefix = line.substring(0, m.range.first)
        // 前缀只允许由噪声字符、空白、少量字母组成
        val suspicious = prefix.all { c ->
            c.isWhitespace() || c in decorationChars || c.isLetter() || c.isDigit()
        }
        // 且必须包含至少一个噪声字符（否则可能是正常题干，如 "1.在心肺..."）
        val hasNoise = prefix.any { it in decorationChars } ||
            (prefix.any { it.isLetter() } && prefix.trim().length <= 3)
        return if (suspicious && hasNoise) line.substring(m.range.first) else line
    }

    /** 中文之间的单字空格（在字母数字之外） */
    private val spaceBetweenCjk = Regex("(?<=[\\u4e00-\\u9fff])\\s(?=[\\u4e00-\\u9fff])")

    /** 合并中文之间的单字空格（供带坐标的清洗管线单行调用） */
    fun mergeCjkSpacing(line: String): String = line.replace(spaceBetweenCjk, "")

    /**
     * 清洗 OCR 文本行。
     *
     * @param lines OCR 引擎输出的原始行
     * @param removeDecoration 是否剥离行首圆圈等装饰符
     * @param fixCjkSpacing 是否合并中文之间的单字空格
     */
    fun clean(
        lines: List<String>,
        removeDecoration: Boolean = true,
        fixCjkSpacing: Boolean = true
    ): List<String> {
        val out = mutableListOf<String>()
        for (raw in lines) {
            val line = cleanLine(raw, removeDecoration, fixCjkSpacing) ?: continue
            out += line
        }
        return out
    }

    /**
     * 单行清洗（与 [clean] 同规则）；返回 null 表示该行应被丢弃。
     * 供带坐标的引擎结果做「文本-坐标」一一对应清洗，避免整行过滤导致坐标错位。
     */
    fun cleanLine(
        raw: String,
        removeDecoration: Boolean = true,
        fixCjkSpacing: Boolean = true
    ): String? {
        var line = raw.trim().replace(Regex("[ \\t]+"), " ")
        if (line.isEmpty()) return null

        // 1) 噪声行过滤：整行都是符号
        if (noiseOnly.matches(line)) return null
        // 2) 噪声行过滤（无中文 + 无选项标签 + 短碎屑形态）
        //    典型噪声：「Eo5 c c2」「G0O」「〇〇」——多由单选圆圈/图标被误识产生。
        //    判定：无中文、非选项行、且由若干个 ≤3 字符的短 token 组成。
        val hasCjk = line.any { it.code in 0x4E00..0x9FFF }
        val looksLikeOption = optionLabelStart.containsMatchIn(line)
        if (!hasCjk && !looksLikeOption && isShortDebris(line)) {
            // 排除「21:03」「166:38:55」「195」这类纯数值（可能是统计信息）
            val isNumericLike = line.all { it.isDigit() || it in ":：. " }
            if (!isNumericLike) return null
        }

        // 3) 行首装饰符剥离
        if (removeDecoration) {
            line = stripLeadingDecoration(line)
        }

        // 4) 中文单字空格合并
        if (fixCjkSpacing) {
            line = line.replace(spaceBetweenCjk, "")
        }

        return if (line.isEmpty()) null else line
    }

    /**
     * 选项字母标签归一化：`c.` → `C.`，`a、` → `A、`
     * 只影响行首的单个字母 + 分隔符，不动正文中的字母。
     */
    fun normalizeOptionLabels(lines: List<String>): List<String> =
        lines.map { line ->
            line.replace(Regex("^\\s*([a-f])(\\s*[.、．:：])"), { m ->
                m.groupValues[1].uppercase() + m.groupValues[2]
            })
        }

    /**
     * 修复「被误识的选项标签前缀」。
     *
     * 真机实测（ML Kit 16.0.1）：单选圆圈被识别成 `0`/`O` 并粘在标签前，
     *   `A. 小于1秒` → `0A. 小于1秒`
     *   `B. 1-2秒`   → `OB. 1-2秒`
     *   `C. 超过2秒`  → `OC.超过2秒`
     * 标签不可信会导致整个选项行被丢弃 → 选项缺失 → 点错位置。
     *
     * 判定规则：行首形如 `<噪声字符><A-F><分隔符>`，噪声字符是单个
     * 非字母数字的圆形/方形符号，或大写 O/数字 0（圆圈常见误识）。
     */
    private val badLabelPrefix = Regex("^\\s*([0OoQq])([A-Fa-f])(\\s*[.、．:：])")

    /** 修复被误识的选项标签：0A. → A.，OB. → B. */
    fun fixMislabelledOptions(lines: List<String>): List<String> =
        lines.map { line ->
            badLabelPrefix.replace(line) { m ->
                m.groupValues[2].uppercase() + m.groupValues[3]
            }
        }

    /**
     * 完整清洗管线（引擎无关的统一入口）。
     *
     * 顺序有讲究：
     * 1. 噪声行过滤（符号行、短碎屑行）
     * 2. 行首装饰符剥离（圆圈误识）
     * 3. 误识标签修正（0A. → A.）
     * 4. 字母标签大小写归一（c. → C.）
     * 5. 中文单字空格合并（放最后，避免影响前面的正则匹配）
     */
    fun fullPipeline(lines: List<String>): List<String> {
        var out = clean(lines, removeDecoration = true, fixCjkSpacing = false)
        out = fixMislabelledOptions(out)
        out = normalizeOptionLabels(out)
        out = out.map { it.replace(spaceBetweenCjk, "") }
        return out
    }
}
