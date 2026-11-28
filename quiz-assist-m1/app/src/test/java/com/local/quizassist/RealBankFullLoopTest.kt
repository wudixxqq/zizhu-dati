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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 真实题库全链路回归测试（需本机存在题库文件）。
 *
 * 对每道真实题构造「平台页面」（题干带题号 + 选项随机乱序 + 统计卡/题型标签/底部按钮），
 * 验证节点路径与 OCR 路径都能命中正确的选项文字。
 *
 * 题库路径可用系统属性 `-Dquiz.bank=<path>` 指定；找不到时测试自动跳过。
 */
class RealBankFullLoopTest {

    private val bankFile: File? = System.getProperty("quiz.bank")
        ?.let { File(it) }
        ?.takeIf { it.exists() }

    private fun loadQuestions(): List<Question> {
        val file = bankFile!!
        val all = mutableListOf<Question>()
        val seen = mutableSetOf<String>()
        for (sheet in MiniXlsxReader().read(file)) {
            for (q in QuestionBankParser.parse(sheet.name, sheet.rows).questions) {
                if (seen.add(TextNormalizer.normalize(q.stem))) all += q
            }
        }
        return all
    }

    @Test
    fun `真实题库节点路径全链路命中率`() {
        val file = bankFile
        assumeTrue("题库不存在，跳过: ${file?.absolutePath}", file != null)
        val questions = loadQuestions()
        assertTrue("题库应非空", questions.isNotEmpty())

        val decider = MatchDecider(QuestionMatcher(questions))
        val rnd = java.util.Random(20261126)
        var ok = 0
        val failures = mutableListOf<String>()

        for (q in questions) {
            val screenStem = "${rnd.nextInt(195) + 1}.${q.stem}"
            val shuffled = q.options.shuffled(rnd)
            val lines = mutableListOf(
                "在线练习", "166:38:55",
                "总题目", "195", "已完成", "0", "未完成", "195",
                when (q.type) {
                    QuestionType.SINGLE -> "单选题"
                    QuestionType.MULTIPLE -> "多选题"
                    QuestionType.JUDGE -> "判断题"
                },
                screenStem
            )
            shuffled.forEachIndexed { i, o ->
                val label = ('A' + i).toString()
                lines += if (o.letter != null) "$label. ${o.text}" else o.text
            }
            lines += listOf("上一题", "提交试卷", "下一题")

            val snap = NodeScreenParser.parse(lines)
            val d = snap?.let { decider.decide(it) }
            if (d is FlowDecision.Click) {
                val clicked = d.indices.mapNotNull { snap.options.getOrNull(it)?.text }
                val expected = q.answerTexts
                if (d.indices.size == expected.size && expected.all { e ->
                        clicked.any { TextNormalizer.normalize(it) == TextNormalizer.normalize(e) }
                    }
                ) ok++ else failures += "${q.stem.take(20)} 期望=$expected 实际=$clicked"
            } else {
                failures += "${q.stem.take(20)} 决策=$d"
            }
        }
        assertEquals("节点路径失败用例: ${failures.take(5)}", questions.size, ok)
    }

    @Test
    fun `真实题库OCR路径全链路命中率`() {
        val file = bankFile
        assumeTrue("题库不存在，跳过", file != null)
        val questions = loadQuestions()

        val decider = MatchDecider(QuestionMatcher(questions))
        val rnd = java.util.Random(20261126)
        var ok = 0
        val failures = mutableListOf<String>()

        for (q in questions) {
            val screenStem = "${rnd.nextInt(195) + 1}.${q.stem}"
            val shuffled = q.options.shuffled(rnd)
            val ocr = mutableListOf(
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
                val label = ('A' + i).toString()
                // OCR 常把字母与文字拆成两块
                ocr += OcrScreenParser.OcrLine("$label.", Point(80, y))
                ocr += OcrScreenParser.OcrLine(o.text, Point(120, y))
                y += 70
            }
            ocr += OcrScreenParser.OcrLine("上一题", Point(120, y))
            ocr += OcrScreenParser.OcrLine("提交试卷", Point(250, y))
            ocr += OcrScreenParser.OcrLine("下一题", Point(380, y))

            val snap = OcrScreenParser.parse(ocr)
            val d = snap?.let { decider.decide(it) }
            if (d is FlowDecision.Click) {
                val clicked = d.indices.mapNotNull { snap.options.getOrNull(it)?.text }
                val expected = q.answerTexts
                if (d.indices.size == expected.size && expected.all { e ->
                        clicked.any { TextNormalizer.normalize(it) == TextNormalizer.normalize(e) }
                    }
                ) ok++ else failures += "${q.stem.take(20)} 期望=$expected 实际=$clicked"
            } else {
                failures += "${q.stem.take(20)} 决策=$d"
            }
        }
        assertEquals("OCR 路径失败用例: ${failures.take(5)}", questions.size, ok)
    }
}
