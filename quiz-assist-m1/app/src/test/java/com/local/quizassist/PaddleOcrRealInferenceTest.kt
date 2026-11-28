package com.local.quizassist

import com.local.quizassist.core.TextNormalizer
import com.local.quizassist.core.matcher.QuestionMatcher
import com.local.quizassist.core.model.BankOption
import com.local.quizassist.core.model.Question
import com.local.quizassist.core.model.QuestionType
import com.local.quizassist.engine.MatchDecider
import com.local.quizassist.engine.OcrScreenParser
import com.local.quizassist.engine.OcrTextCleaner
import com.local.quizassist.engine.model.FlowDecision
import com.local.quizassist.engine.model.Point
import com.local.quizassist.ocr.ppocr.DetParams
import com.local.quizassist.ocr.ppocr.OnnxOrtRunner
import com.local.quizassist.ocr.ppocr.PpOcrCore
import com.local.quizassist.ocr.ppocr.RecParams
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.BeforeClass
import org.junit.Test
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.util.zip.GZIPInputStream

/**
 * PaddleOCR PP-OCRv6 tiny（Mobile/Slim）**真实推理**全场景测试。
 *
 * 用桌面版 ONNX Runtime 直接加载打包进 assets 的官方 ONNX 模型，
 * 对预生成的中文答题页位图夹具（tools/GenOcrFixtures.java 产出，.argb.gz）
 * 做端到端识别，覆盖：
 * 常规文本 / 模糊文本 / 倾斜文本 / 小字号 / 完整「识别→解析→匹配→决策」链路 / 耗时 / 稳定性。
 *
 * 说明：单测编译类路径是 android.jar（无 java.desktop），
 * 因此图像渲染放在独立工具里，测试只读纯二进制夹具。
 * 模型或夹具缺失时自动跳过（Assume），保证无模型环境不报红。
 */
class PaddleOcrRealInferenceTest {

    companion object {
        private var det: OnnxOrtRunner? = null
        private var rec: OnnxOrtRunner? = null
        private var dict: List<String> = emptyList()

        @BeforeClass
        @JvmStatic
        fun loadModels() {
            val dir = File("src/main/assets/ocr")
            val detFile = File(dir, "ppocrv6_tiny_det.onnx")
            val recFile = File(dir, "ppocrv6_tiny_rec.onnx")
            val dictFile = File(dir, "ppocrv6_tiny_dict.txt")
            Assume.assumeTrue(
                "PP-OCR 模型未就位，跳过真实推理测试",
                detFile.exists() && recFile.exists() && dictFile.exists()
            )
            det = OnnxOrtRunner.create(detFile.readBytes(), intraOpThreads = 4)
            rec = OnnxOrtRunner.create(recFile.readBytes(), intraOpThreads = 4)
            dict = dictFile.readLines()
        }

        @AfterClass
        @JvmStatic
        fun releaseModels() {
            runCatching { det?.close() }
            runCatching { rec?.close() }
        }
    }

    /** 读取 .argb.gz 夹具：返回 (ARGB 像素, 宽, 高) */
    private fun fixture(name: String): Triple<IntArray, Int, Int> {
        val file = File("src/test/resources/ocr_fixtures/$name")
        Assume.assumeTrue("夹具缺失: $name（先运行 tools/GenOcrFixtures.java）", file.exists())
        DataInputStream(GZIPInputStream(FileInputStream(file))).use { in_ ->
            val magic = ByteArray(4).also { in_.readFully(it) }
            check(String(magic) == "QAF1") { "夹具格式错误" }
            val w = in_.readInt()
            val h = in_.readInt()
            val px = IntArray(w * h) { in_.readInt() }
            return Triple(px, w, h)
        }
    }

    /** 引擎输出（与 PaddleOcrEngine 完全相同的清洗规则） */
    private fun recognize(argb: IntArray, w: Int, h: Int, dp: DetParams = DetParams()): List<OcrScreenParser.OcrLine> {
        val boxes = PpOcrCore.recognize(argb, w, h, det!!, rec!!, dict, dp, RecParams())
        println("原始框 (${boxes.size}): " + boxes.joinToString(" | ") {
            val xs = floatArrayOf(it.quad[0], it.quad[2], it.quad[4], it.quad[6])
            val ys = floatArrayOf(it.quad[1], it.quad[3], it.quad[5], it.quad[7])
            "${it.text}#${String.format("%.2f", it.score)}@[${xs.min().toInt()}-${xs.max().toInt()},${ys.min().toInt()}-${ys.max().toInt()}]"
        })
        val out = ArrayList<OcrScreenParser.OcrLine>()
        for (box in boxes) {
            var line = OcrTextCleaner.cleanLine(box.text, removeDecoration = true, fixCjkSpacing = false) ?: continue
            line = OcrTextCleaner.fixMislabelledOptions(listOf(line)).first()
            line = OcrTextCleaner.normalizeOptionLabels(listOf(line)).first()
            line = OcrTextCleaner.mergeCjkSpacing(line)
            if (line.isEmpty()) continue
            val segs = OcrScreenParser.splitMergedNavLine(line)
            if (segs != null) {
                val xs = floatArrayOf(box.quad[0], box.quad[2], box.quad[4], box.quad[6])
                val minX = xs.min()
                val maxX = xs.max()
                for ((seg, rel) in segs) out += OcrScreenParser.OcrLine(seg, Point((minX + (maxX - minX) * rel).toInt(), box.centerY))
            } else {
                out += OcrScreenParser.OcrLine(line, Point(box.centerX, box.centerY))
            }
        }
        return out
    }

    private fun dump(lines: List<OcrScreenParser.OcrLine>): String =
        lines.joinToString("\n") { "  ${it.text} @${it.center.x},${it.center.y}" }

    private fun containsNormalized(lines: List<OcrScreenParser.OcrLine>, target: String): Boolean {
        val t = TextNormalizer.normalize(target)
        return lines.any { TextNormalizer.normalize(it.text).contains(t) }
    }

    @Test
    fun `真实截图按钮区-碎片框合并后整词识别`() {
        // 夹具来源：真机截图 shot.jpg 底部按钮区裁剪（白字蓝底按钮，历史碎片化重灾区）
        val (argb, w, h) = fixture("nav_crop.argb.gz")
        val lines = recognize(argb, w, h)
        println("按钮区 (${lines.size} 行):\n${dump(lines)}")
        assertTrue("应识别出「上一题」", lines.any { it.text.contains("上一题") })
        assertTrue("应识别出「下一题」", lines.any { it.text.contains("下一") })
        assertTrue("应识别出「提交试卷」", lines.any { it.text.contains("提交试卷") })
    }

    @Test
    fun `真机失败帧-高页面下一题按钮可翻页`() {
        // 夹具来源：2026-11-28 09:12 真机 debug_capture.png（第 6 题：题干 3 行 + 长选项把
        // 按钮行顶到 y≈1635，「下一题」被 DB 拆成「下」+「题」碎片、中间「一」未检出，
        // 当时导致 BUTTON_NOT_FOUND 暂停）。用生产参数 limitSideLen=1280 复现。
        val (argb, w, h) = fixture("q6_tallpage.argb.gz")
        val lines = recognize(argb, w, h, DetParams(limitSideLen = 1280))
        println("q6 高页面 (${lines.size} 行):\n${dump(lines)}")

        val next = lines.firstOrNull { it.text.contains("下一") }
        assertTrue("应识别出完整的「下一题」按钮行", next != null)
        assertTrue("按钮行 y 应≈1635：${next!!.center.y}", next.center.y in 1560..1700)

        // 全链路：解析器应给出可用的翻页坐标
        val snap = OcrScreenParser.parse(lines)
        assertTrue("应解析出快照", snap != null)
        assertTrue("应识别到翻页按钮", snap!!.hasNextButton)
        val c = snap.nextButtonCenter!!
        assertTrue("翻页坐标 x 应落在下一题按钮内(720~900)：${c.x}", c.x in 720..900)
        assertTrue("翻页坐标 y 合理：${c.y}", c.y in 1560..1700)
    }

    @Test
    fun `真机q7失败帧-ROI兜底恢复下一题按钮`() {
        // 夹具来源：2026-11-28 09:21 真机 debug_capture.png（第 7 题）。
        // 失败模式：白字亮青底「下一题」被 DB 整词漏检（按钮行只剩「题」碎片），
        // 引擎 ROI 兜底（提交试卷右侧 det=false 直识）应恢复按钮坐标。
        val (argb, w, h) = fixture("q7_navrow_lost.argb.gz")
        val lines = recognize(argb, w, h, DetParams(limitSideLen = 1280))
        println("q7 兜底后 (${lines.size} 行):\n${dump(lines)}")

        val next = lines.firstOrNull { it.text.contains("下一") }
        assertTrue("ROI 兜底应恢复「下一题」行", next != null)
        assertTrue("x 应落在下一题按钮内(740~880)：${next!!.center.x}", next.center.x in 720..900)
        assertTrue("y 应在按钮行(≈1452)：${next.center.y}", next.center.y in 1400..1500)

        val snap = OcrScreenParser.parse(lines)
        assertTrue("应解析出快照", snap != null)
        assertTrue("翻页按钮应可用", snap!!.hasNextButton)
        val c = snap.nextButtonCenter!!
        assertTrue("翻页坐标应落在按钮内：${c.x},${c.y}", c.x in 720..900 && c.y in 1400..1500)
    }

    @Test
    fun `ROI兜底不误触发-按钮正常识别时不追加`() {
        // normal 夹具按钮行是单个合并框「上一题 下一题 提交试卷」→ 含「下一」关键词，
        // 兜底必须跳过（否则会给正常页面多出一条合成行）
        val (argb, w, h) = fixture("full_1080x2400.argb.gz")
        val lines = recognize(argb, w, h)
        val nextLines = lines.filter { it.text.contains("下一") }
        assertTrue("「下一题」应只来自真实识别行，兜底不重复追加：$nextLines", nextLines.size == 1)
    }

    @Test
    fun `E2E-q87帧像素到决策-判断题自动作答`() {
        // 端到端集成：真机异常帧像素 → OCR → 解析(含续行合并) → 匹配(题型过滤/同义消歧) → 点击决策。
        // 修复前该帧在真机 PAUSE「命中 2 道相似题目」；修复后应产出 Click「正确」。
        val (argb, w, h) = fixture("q87_frame.argb.gz")
        val lines = recognize(argb, w, h, DetParams(limitSideLen = 1280))
        val snap = OcrScreenParser.parse(lines)
        assertTrue("应解析出快照", snap != null)
        println("E2E 题干=${snap!!.stem} 选项=${snap.options.map { it.text }} 题型=${snap.type}")
        assertTrue("题干应含主语「液氨充装」", snap.stem.contains("液氨充装"))

        val bank = listOf(
            Question(
                QuestionType.JUDGE,
                "液氨充装未使用万向管道充装系统，属于《化工和危险化学品生产经营企业重大生产安全事故隐患判定准则》中规定的重大事故隐患判定情形",
                listOf(BankOption('A', "正确"), BankOption('B', "错误")), "A", listOf("对")
            ),
            Question(
                QuestionType.SINGLE,
                "《化工和危险化学品生产经营企业重大生产安全事故隐患判定准则》自（ ）实施",
                listOf(BankOption('A', "2025.1.1"), BankOption('B', "2026.9.30")), "B", listOf("2026.9.30")
            )
        )
        val d = MatchDecider(QuestionMatcher(bank)).decide(snap)
        println("E2E 决策 = $d")
        assertTrue("应产出点击决策（不再 PAUSE），实际=$d", d is FlowDecision.Click)
        assertEquals("应点「正确」", listOf(0), (d as FlowDecision.Click).indices)
    }

    @Test
    fun `真机q28-超短选项ROI放大二次识别恢复`() {
        // 夹具来源：2026-11-28 11:20 真机暂停界面截图（第 28 题，选项 A.二 B.一 C.一、二 肉眼可见）。
        // 主档（1280）：超短/稀疏/灰色选项全部漏检，选项区只剩噪声框；
        // ROI 档（944-1422 裁剪 ×2 放大 + thresh .15/boxThresh .3）：应恢复 A/B/C 选项行。
        val (argb, w, h) = fixture("q28_pause.argb.gz")
        val main = recognize(argb, w, h, DetParams(limitSideLen = 1280))
        println("q28 主档 (${main.size} 行): " + main.joinToString(" | ") { it.text })
        val optRegex = Regex("^\\s*[A-F][.、．:：]")
        assertTrue("主档不应有选项行（复现漏检）", main.none { optRegex.containsMatchIn(it.text) })

        val roi = com.local.quizassist.ocr.ppocr.PpOcrCore.cropUpscale2x(argb, w, h, 944, 1422)!!
        val boxes = com.local.quizassist.ocr.ppocr.PpOcrCore.recognize(
            roi.first, roi.second, roi.third, det!!, rec!!, dict,
            DetParams(limitSideLen = 1920, thresh = 0.15f, boxThresh = 0.3f), RecParams()
        )
        println("ROI 原始框 (${boxes.size}): " + boxes.joinToString(" | ") { "${it.text}#${String.format(java.util.Locale.US, "%.2f", it.score)}" })
        val texts = boxes.map { it.text }
        val optCount = texts.count { optRegex.containsMatchIn(it) }
        assertTrue("ROI 档应恢复 ≥2 个带字母选项行，实际 $optCount: $texts", optCount >= 2)
        assertTrue("选项文字应含「一」或「二」", texts.any { it.contains("一") || it.contains("二") })
    }

    // ---------- 场景 1：常规文本 ----------

    @Test
    fun `常规文本-全行识别且坐标有序`() {
        val (argb, w, h) = fixture("normal_800x700.argb.gz")
        val t0 = System.currentTimeMillis()
        val lines = recognize(argb, w, h)
        println("常规文本 (${System.currentTimeMillis() - t0}ms, ${lines.size} 行):\n${dump(lines)}")

        assertTrue("题干应识别", containsNormalized(lines, "在心肺复苏急救中推荐的每次吹气时间为"))
        assertTrue("选项A", containsNormalized(lines, "小于1秒"))
        assertTrue("选项B", containsNormalized(lines, "1-2秒"))
        assertTrue("选项C", containsNormalized(lines, "超过2秒"))
        assertTrue("下一题按钮", lines.any { it.text.contains("下一") })
        // 坐标自上而下有序
        val ys = lines.map { it.center.y }
        assertTrue("y 应递增（阅读顺序）", ys.zipWithNext().all { it.first <= it.second })
    }

    // ---------- 场景 2：模糊文本 ----------

    @Test
    fun `模糊文本-关键行仍可识别`() {
        val (argb, w, h) = fixture("blur_800x700.argb.gz")
        val lines = recognize(argb, w, h)
        println("模糊文本 (${lines.size} 行):\n${dump(lines)}")

        assertTrue("模糊后题干应识别", containsNormalized(lines, "在心肺复苏急救中推荐的每次吹气时间为"))
        assertTrue("模糊后选项B应识别", containsNormalized(lines, "1-2秒"))
    }

    // ---------- 场景 3：倾斜文本 ----------

    @Test
    fun `倾斜文本-透视裁剪可恢复`() {
        val (argb, w, h) = fixture("tilt_900x800.argb.gz")
        val lines = recognize(argb, w, h)
        println("倾斜8° (${lines.size} 行):\n${dump(lines)}")

        assertTrue("倾斜后题干应识别", containsNormalized(lines, "在心肺复苏急救中推荐的每次吹气时间为"))
        assertTrue("倾斜后选项应识别", containsNormalized(lines, "1-2秒"))
    }

    // ---------- 场景 4：小字号 ----------

    @Test
    fun `小字号-题干仍可识别`() {
        val (argb, w, h) = fixture("small_800x700.argb.gz")
        val lines = recognize(argb, w, h)
        println("小字号22px (${lines.size} 行):\n${dump(lines)}")

        assertTrue("小字号题干", containsNormalized(lines, "在心肺复苏急救中推荐的每次吹气时间为"))
        assertTrue("小字号选项B", containsNormalized(lines, "1-2秒"))
    }

    // ---------- 场景 5：完整链路（识别→解析→匹配→决策） ----------

    @Test
    fun `完整链路-真实推理产出点击决策`() {
        val (argb, w, h) = fixture("full_1080x2400.argb.gz")
        val t0 = System.currentTimeMillis()
        val lines = recognize(argb, w, h)
        val elapsed = System.currentTimeMillis() - t0
        println("1080x2400 全页 (${elapsed}ms, ${lines.size} 行):\n${dump(lines)}")
        // 时效要求（docs 场景定义：每题 200~1500ms；桌面 CPU 与手机同量级，放宽到 4s 兜底 CI 抖动）
        assertTrue("全页识别耗时应 < 4000ms，实际 ${elapsed}ms", elapsed < 4000)

        val snap = OcrScreenParser.parse(lines)
        assertTrue("应解析出快照", snap != null)
        println("题干=${snap!!.stem} 选项=${snap.options.map { it.text }} hasNext=${snap.hasNextButton}")

        val bank = listOf(
            Question(
                QuestionType.SINGLE,
                "在心肺复苏急救中推荐的每次吹气时间为[  ]。",
                listOf(BankOption('A', "小于1秒"), BankOption('B', "1-2秒"), BankOption('C', "超过2秒")),
                "B", listOf("1-2秒")
            )
        )
        val d = MatchDecider(QuestionMatcher(bank)).decide(snap)
        println("决策 = $d")
        assertTrue("应产出点击决策", d is FlowDecision.Click)
        assertTrue("应点击「1-2秒」(index 1)", (d as FlowDecision.Click).indices.contains(1))
        // 同行多按钮被检测框合并 → 引擎应拆回独立行，翻页按钮坐标可用
        assertTrue("翻页按钮应被识别", snap.hasNextButton)
        val next = snap.nextButtonCenter!!
        println("下一题坐标 = ${next.x},${next.y}")
        assertTrue("下一题 x 应接近按钮区(≈480)：${next.x}", next.x in 380..580)
        assertTrue("下一题 y 合理", next.y in 1000..1400)
    }

    // ---------- 场景 6：稳定性（同图多次结果一致） ----------

    @Test
    fun `稳定性-同图两次识别结果一致`() {
        val (argb, w, h) = fixture("normal_800x700.argb.gz")
        val a = recognize(argb, w, h).map { it.text }
        val b = recognize(argb, w, h).map { it.text }
        println("稳定性: ${a.size} vs ${b.size}")
        assertTrue("两次结果行数一致", a.isNotEmpty() && a == b)
    }
}
