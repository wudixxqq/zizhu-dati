package com.local.quizassist

import com.local.quizassist.core.TextNormalizer
import com.local.quizassist.core.matcher.QuestionMatcher
import com.local.quizassist.core.model.Question
import com.local.quizassist.core.model.QuestionType
import com.local.quizassist.data.import.QuestionBankParser
import com.local.quizassist.data.xlsx.MiniXlsxReader
import com.local.quizassist.engine.MatchDecider
import com.local.quizassist.engine.NodeScreenParser
import com.local.quizassist.engine.OcrScreenParser
import com.local.quizassist.engine.model.FlowDecision
import com.local.quizassist.engine.model.Point
import java.io.File

/**
 * 全链路实战验证：真实题库 × 模拟平台页面（选项乱序）→ 决策正确性。
 *
 * 模拟方式：对每道真实题，构造一个「平台页面」——
 *   - 题干带题号前缀（平台会加）
 *   - 选项顺序随机打乱（验证乱序兼容）
 *   - 页面含统计卡/计时器/题型标签/三个底部按钮（验证不污染）
 * 然后走 NodeScreenParser → MatchDecider，检查是否点击了正确的选项文字。
 */
fun main(args: Array<String>) {
    if (args.isEmpty()) {
        println("用法: VerifyFullLoopKt <xlsx>")
        return
    }
    val file = File(args[0])
    val sheets = MiniXlsxReader().read(file)

    // 导入 + 去重
    val all = mutableListOf<Question>()
    val seen = mutableSetOf<String>()
    for (sheet in sheets) {
        for (q in QuestionBankParser.parse(sheet.name, sheet.rows).questions) {
            if (seen.add(TextNormalizer.normalize(q.stem))) all += q
        }
    }
    println("题库导入：${all.size} 题")

    val decider = MatchDecider(QuestionMatcher(all))

    var ok = 0
    var fail = 0
    var skipped = 0
    var paused = 0
    val failures = mutableListOf<String>()

    // 固定随机种子，保证可复现
    val rnd = java.util.Random(20261126)

    for (q in all) {
        // 平台题干：加题号前缀
        val screenStem = "${rnd.nextInt(195) + 1}.${q.stem}"
        // 平台选项：随机打乱顺序
        val shuffled = q.options.shuffled(rnd)
        val labels = ('A'..'F').toList()

        // ---- 构造节点路径页面 ----
        val nodeLines = mutableListOf(
            "在线练习",
            "166:38:55",
            "总题目", "195", "已完成", "0", "未完成", "195",
            when (q.type) {
                QuestionType.SINGLE -> "单选题"
                QuestionType.MULTIPLE -> "多选题"
                QuestionType.JUDGE -> "判断题"
            },
            screenStem
        )
        shuffled.forEachIndexed { i, o ->
            val label = labels[i]
            nodeLines += if (o.letter != null && o.text.isNotEmpty()) {
                "$label. ${o.text}"
            } else {
                o.text
            }
        }
        nodeLines += listOf("上一题", "提交试卷", "下一题")

        val snap = NodeScreenParser.parse(nodeLines)
        if (snap == null) {
            fail++; failures += "解析失败: ${q.stem.take(25)}"; continue
        }

        when (val d = decider.decide(snap)) {
            is FlowDecision.Click -> {
                // 校验：被点击的屏幕选项文字应覆盖题库全部答案文字
                val clicked = d.indices.mapNotNull { snap.options.getOrNull(it)?.text }
                val expected = q.answerTexts
                val hit = expected.all { e -> clicked.any { TextNormalizer.normalize(it) == TextNormalizer.normalize(e) } }
                if (hit && d.indices.size == expected.size) ok++
                else {
                    fail++
                    failures += "点击错误: 题=${q.stem.take(20)} 期望=${expected} 实际=${clicked}"
                }
            }
            is FlowDecision.Skip -> { skipped++; failures += "未收录: ${q.stem.take(25)}" }
            is FlowDecision.Pause -> { paused++; failures += "歧义暂停: ${q.stem.take(20)} ${d.reason} ${d.detail}" }
            is FlowDecision.StopAtSubmit -> { fail++; failures += "误判提交页: ${q.stem.take(20)}" }
            is FlowDecision.NoQuestion -> { fail++; failures += "无题目: ${q.stem.take(20)}" }
        }
    }

    println("---- 节点路径全链路 ----")
    println("正确=$ok 失败=$fail 未收录=$skipped 歧义=$paused")
    println("正确率=${if (all.isEmpty()) 0 else ok * 100 / all.size}%")
    failures.take(10).forEach { println("  ! $it") }

    // ---- OCR 路径同样验证（构造元素级 OCR 输入） ----
    var okOcr = 0
    var failOcr = 0
    val ocrFailures = mutableListOf<String>()
    val rnd2 = java.util.Random(20261126)
    for (q in all) {
        val screenStem = "${rnd2.nextInt(195) + 1}.${q.stem}"
        val shuffled = q.options.shuffled(rnd2)
        val labels = ('A'..'F').toList()
        val ocrLines = mutableListOf(
            OcrScreenParser.OcrLine("在线练习", Point(200, 100)),
            OcrScreenParser.OcrLine("总题目", Point(80, 180)),
            OcrScreenParser.OcrLine("195", Point(80, 220)),
            OcrScreenParser.OcrLine("已完成", Point(220, 180)),
            OcrScreenParser.OcrLine("0", Point(220, 220)),
            OcrScreenParser.OcrLine("未完成", Point(360, 180)),
            OcrScreenParser.OcrLine("195", Point(360, 220)),
            OcrScreenParser.OcrLine(
                when (q.type) {
                    QuestionType.SINGLE -> "单选题"
                    QuestionType.MULTIPLE -> "多选题"
                    QuestionType.JUDGE -> "判断题"
                }, Point(60, 320)
            ),
            OcrScreenParser.OcrLine(screenStem, Point(60, 380))
        )
        var y = 450
        shuffled.forEachIndexed { i, o ->
            val label = labels[i]
            // OCR 常把字母与文字拆成两块
            ocrLines += OcrScreenParser.OcrLine("$label.", Point(80, y))
            ocrLines += OcrScreenParser.OcrLine(o.text, Point(120, y))
            y += 70
        }
        ocrLines += OcrScreenParser.OcrLine("上一题", Point(120, y))
        ocrLines += OcrScreenParser.OcrLine("提交试卷", Point(250, y))
        ocrLines += OcrScreenParser.OcrLine("下一题", Point(380, y))

        val snap = OcrScreenParser.parse(ocrLines)
        if (snap == null) {
            failOcr++; ocrFailures += "解析失败: ${q.stem.take(25)}"; continue
        }
        when (val d = decider.decide(snap)) {
            is FlowDecision.Click -> {
                val clicked = d.indices.mapNotNull { snap.options.getOrNull(it)?.text }
                val expected = q.answerTexts
                if (expected.size == d.indices.size &&
                    expected.all { e -> clicked.any { TextNormalizer.normalize(it) == TextNormalizer.normalize(e) } }
                ) okOcr++ else {
                    failOcr++
                    ocrFailures += "点击错误: type=${q.type} 题=${q.stem.take(20)} 期望=$expected 实际=$clicked 屏幕选项=${snap.options.map { it.text }} 解析题干=${snap.stem.take(25)}"
                }
            }
            is FlowDecision.Skip -> { failOcr++; ocrFailures += "未收录: ${q.stem.take(25)}" }
            is FlowDecision.Pause -> { failOcr++; ocrFailures += "歧义: ${q.stem.take(20)} ${d.reason} ${d.detail}" }
            else -> { failOcr++; ocrFailures += "其他: ${q.stem.take(20)}" }
        }
    }
    println("---- OCR 路径全链路 ----")
    println("正确=$okOcr 失败=$failOcr 正确率=${if (all.isEmpty()) 0 else okOcr * 100 / all.size}%")
    ocrFailures.take(12).forEach { println("  ! $it") }
    // 详细失败写入 UTF-8 文件，避免控制台编码问题
    if (ocrFailures.isNotEmpty()) {
        File("C:/Users/Administrator/AppData/Local/Temp/ocr_failures.txt")
            .writeText(ocrFailures.joinToString("\n"))
        println("详细失败已写入 ocr_failures.txt")
    }
}
